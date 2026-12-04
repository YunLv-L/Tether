using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using TetherAgent.Models;

namespace TetherAgent.Services;

/// <summary>
/// 身份与链路服务：UDP 广播发现 + TCP 三次握手 + 长连接保活 + 指令通道。
///
/// 协议（全部为 UTF-8 文本，TCP 以 '\n' 结尾）：
///   UDP 5555  PC -> 广播  TETHER_AGENT|name|ip|machineCode|ts
///             手机 -> 单播 TETHER_ACK|name|machineCode|ts
///   TCP 5556  PC -> SYN|pcMachineCode|pcName / 手机 -> SYN-ACK|androidMachineCode|androidName
///             PC -> ACK|androidMachineCode / 手机 -> CONNECTED|androidName|androidMachineCode
///             随后双向 PING / PONG
///   TCP 5556  短连接：手机 -> PING 或 CMD|androidMachineCode|command
/// </summary>
public sealed class IdentityService : IDisposable
{
    public const int UdpPort = 5555;
    public const int TcpPort = 5556;

    private const int HandshakeTimeoutMs = 5000;
    private const int PeerTimeoutSeconds = 30;
    private const int DiscoveryTtlSeconds = 60;
    private const int BroadcastIntervalMs = 5000;
    private const int HeartbeatIntervalMs = 10000;

    private readonly string _deviceName;
    private readonly string _machineCode;
    private readonly CommandService _commands = new();

    private readonly ConcurrentDictionary<string, VerifiedPeer> _verified = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, DiscoveredPeer> _discovered = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, SemaphoreSlim> _handshakeGates = new(StringComparer.Ordinal);

    private CancellationTokenSource? _cts;
    private UdpClient? _udp;
    private TcpListener? _listener;
    private volatile bool _running;

    public event Action? PeersChanged;
    public event Action<string>? Log;

    public string MachineCode => _machineCode;
    public string DeviceName => _deviceName;

    public IdentityService()
    {
        _deviceName = Sanitize(Environment.MachineName);
        _machineCode = MachineCodeGenerator.Generate();
        LoadPeers();
    }

    // ================================================================
    //  生命周期
    // ================================================================
    public void Start()
    {
        if (_running) return;
        _running = true;
        _cts = new CancellationTokenSource();
        var token = _cts.Token;

        try
        {
            _udp = new UdpClient(AddressFamily.InterNetwork);
            _udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _udp.Client.Bind(new IPEndPoint(IPAddress.Any, UdpPort));
            _udp.EnableBroadcast = true;
        }
        catch (Exception ex)
        {
            Report($"UDP {UdpPort} 启动失败: {ex.Message}");
        }

        try
        {
            _listener = new TcpListener(IPAddress.Any, TcpPort);
            _listener.Start();
        }
        catch (Exception ex)
        {
            Report($"TCP {TcpPort} 启动失败: {ex.Message}");
        }

        Task.Run(() => UdpLoop(token), token);
        Task.Run(() => BroadcastLoop(token), token);
        Task.Run(() => AcceptLoop(token), token);
        Task.Run(() => HeartbeatLoop(token), token);

        Report($"服务已启动，设备码 {_machineCode}");
    }

    public void Stop()
    {
        if (!_running) return;
        _running = false;
        try { _cts?.Cancel(); } catch { }
        try { _udp?.Dispose(); } catch { }
        try { _listener?.Stop(); } catch { }

        foreach (var peer in _verified.Values)
        {
            ClosePeer(peer);
        }
        SavePeers();
        PeersChanged?.Invoke();
    }

    public void Dispose() => Stop();

    // ================================================================
    //  对外查询 / 操作
    // ================================================================
    public IReadOnlyList<DeviceInfo> GetDevices()
    {
        var list = _verified.Values
            .Select(p => p.ToDeviceInfo())
            .ToList();

        var verifiedCodes = _verified.Keys.ToHashSet(StringComparer.Ordinal);
        foreach (var discovered in _discovered.Values)
        {
            if (verifiedCodes.Contains(discovered.MachineCode)) continue;
            list.Add(new DeviceInfo
            {
                Id = discovered.MachineCode,
                Name = discovered.Name,
                Ip = discovered.Ip,
                MachineCode = discovered.MachineCode,
                IsOnline = false,
                IsVerified = false,
                LastSeen = discovered.SeenAt
            });
        }

        return list
            .OrderByDescending(d => d.IsOnline)
            .ThenBy(d => d.Name, StringComparer.CurrentCultureIgnoreCase)
            .ToList();
    }

    public int OnlineCount => _verified.Values.Count(p => p.IsOnline);

    public bool IsTrusted(string machineCode)
        => !string.IsNullOrEmpty(machineCode) && _verified.ContainsKey(machineCode);

    /// <summary>立即广播一次，便于界面上的“刷新”按钮。</summary>
    public void BroadcastDiscovery() => SendBroadcast();

    /// <summary>主动向某台已发现设备发起握手。</summary>
    public Task ConnectAsync(string machineCode)
    {
        if (!_discovered.TryGetValue(machineCode, out var peer)) return Task.CompletedTask;
        return HandshakeAsync(peer);
    }

    // ================================================================
    //  UDP
    // ================================================================
    private async Task UdpLoop(CancellationToken token)
    {
        var udp = _udp;
        if (udp == null) return;

        while (!token.IsCancellationRequested)
        {
            UdpReceiveResult result;
            try
            {
                result = await udp.ReceiveAsync(token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (Exception ex)
            {
                if (!_running) break;
                Report($"UDP 接收异常: {ex.Message}");
                continue;
            }

            try
            {
                var ip = result.RemoteEndPoint.Address.ToString();
                if (IPAddress.IsLoopback(result.RemoteEndPoint.Address)) continue;

                var text = Encoding.UTF8.GetString(result.Buffer).Trim();
                var peer = ParseDiscovery(text, ip);
                if (peer == null) continue;
                if (peer.MachineCode == _machineCode) continue;

                peer.SeenAt = DateTime.UtcNow;
                _discovered[peer.MachineCode] = peer;

                if (_verified.TryGetValue(peer.MachineCode, out var verifiedPeer))
                {
                    verifiedPeer.Ip = ip;
                    verifiedPeer.LastSeen = DateTime.UtcNow;
                }

                _ = HandshakeAsync(peer);
            }
            catch (Exception ex)
            {
                Report($"解析广播失败: {ex.Message}");
            }
        }
    }

    private async Task BroadcastLoop(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            SendBroadcast();
            try
            {
                await Task.Delay(BroadcastIntervalMs, token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    private void SendBroadcast()
    {
        var udp = _udp;
        if (udp == null) return;

        try
        {
            var localIp = GetLocalIPv4();
            var payload = Encoding.UTF8.GetBytes(
                $"TETHER_AGENT|{_deviceName}|{localIp}|{_machineCode}|{DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}");

            var targets = new HashSet<string>(StringComparer.Ordinal) { "255.255.255.255" };
            foreach (var address in GetLocalAddresses())
            {
                var broadcast = GetBroadcastAddress(address);
                if (broadcast != null) targets.Add(broadcast);
            }

            foreach (var target in targets)
            {
                try
                {
                    var endpoint = new IPEndPoint(IPAddress.Parse(target), UdpPort);
                    udp.Send(payload, payload.Length, endpoint);
                }
                catch
                {
                    // 单个网卡失败不影响其它网段
                }
            }
        }
        catch (Exception ex)
        {
            Report($"广播失败: {ex.Message}");
        }
    }

    private DiscoveredPeer? ParseDiscovery(string text, string sourceIp)
    {
        var parts = text.Split('|');
        if (parts.Length < 4) return null;

        if (parts[0] == "TETHER_ACK")
        {
            // TETHER_ACK|name|machineCode|ts
            var code = parts[2].Trim();
            if (code.Length == 0) return null;
            return new DiscoveredPeer
            {
                MachineCode = code,
                Name = string.IsNullOrWhiteSpace(parts[1]) ? "Android" : parts[1].Trim(),
                Ip = sourceIp
            };
        }

        if (parts[0] == "TETHER")
        {
            // TETHER|name|ip|machineCode|ts
            var code = parts[3].Trim();
            if (code.Length == 0) return null;
            var ip = string.IsNullOrWhiteSpace(parts[2]) ? sourceIp : parts[2].Trim();
            return new DiscoveredPeer
            {
                MachineCode = code,
                Name = string.IsNullOrWhiteSpace(parts[1]) ? "Android" : parts[1].Trim(),
                Ip = ip
            };
        }

        return null;
    }

    // ================================================================
    //  TCP 服务端（接收手机的 PING / CMD 短连接）
    // ================================================================
    private async Task AcceptLoop(CancellationToken token)
    {
        var listener = _listener;
        if (listener == null) return;

        while (!token.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await listener.AcceptTcpClientAsync(token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (Exception ex)
            {
                if (!_running) break;
                Report($"接受连接失败: {ex.Message}");
                continue;
            }

            _ = Task.Run(() => HandleIncomingAsync(client), CancellationToken.None);
        }
    }

    private async Task HandleIncomingAsync(TcpClient client)
    {
        try
        {
            using (client)
            {
                client.NoDelay = true;
                client.ReceiveTimeout = 8000;

                using var stream = client.GetStream();
                using var reader = new StreamReader(stream, Encoding.UTF8, false, 4096, true);
                using var writer = new StreamWriter(stream, new UTF8Encoding(false), 4096, true)
                {
                    AutoFlush = true,
                    NewLine = "\n"
                };

                string? line;
                try
                {
                    line = await reader.ReadLineAsync()
                        .WaitAsync(TimeSpan.FromSeconds(8))
                        .ConfigureAwait(false);
                }
                catch (TimeoutException)
                {
                    return;
                }

                if (string.IsNullOrWhiteSpace(line)) return;
                var text = line.Trim();

                if (text.StartsWith("PING", StringComparison.Ordinal))
                {
                    await writer.WriteLineAsync($"PONG|{_deviceName}|{GetLocalIPv4()}|{_machineCode}")
                        .ConfigureAwait(false);
                    return;
                }

                if (text.StartsWith("CMD|", StringComparison.Ordinal))
                {
                    var parts = text.Split('|', 3);
                    if (parts.Length < 3)
                    {
                        await writer.WriteLineAsync("RESULT|err|BAD_REQUEST").ConfigureAwait(false);
                        return;
                    }

                    var code = parts[1].Trim();
                    var verb = parts[2].Trim();

                    if (!IsTrusted(code))
                    {
                        await writer.WriteLineAsync("RESULT|err|UNAUTHORIZED").ConfigureAwait(false);
                        Report($"拒绝未信任设备的指令请求: {code}");
                        return;
                    }

                    var result = _commands.Execute(verb);
                    await writer.WriteLineAsync(result.ToProtocol()).ConfigureAwait(false);
                    Report($"收到指令 [{verb}] → {result.Message}");
                    return;
                }

                await writer.WriteLineAsync("RESULT|err|UNSUPPORTED").ConfigureAwait(false);
            }
        }
        catch (Exception ex)
        {
            Report($"处理连接异常: {ex.Message}");
        }
    }

    // ================================================================
    //  握手
    // ================================================================
    private async Task HandshakeAsync(DiscoveredPeer discovered)
    {
        var gate = _handshakeGates.GetOrAdd(discovered.MachineCode, _ => new SemaphoreSlim(1, 1));
        if (!await gate.WaitAsync(0).ConfigureAwait(false)) return;

        try
        {
            if (_verified.TryGetValue(discovered.MachineCode, out var existing) && existing.IsOnline) return;
            if (!IPAddress.TryParse(discovered.Ip, out var address)) return;

            using var timeout = new CancellationTokenSource(HandshakeTimeoutMs);
            var client = new TcpClient { NoDelay = true };
            try
            {
                await client.ConnectAsync(address, TcpPort, timeout.Token).ConfigureAwait(false);
            }
            catch
            {
                client.Dispose();
                return;
            }

            var stream = client.GetStream();
            var reader = new StreamReader(stream, Encoding.UTF8);
            var writer = new StreamWriter(stream, new UTF8Encoding(false)) { AutoFlush = true, NewLine = "\n" };

            await writer.WriteLineAsync($"SYN|{_machineCode}|{_deviceName}").ConfigureAwait(false);
            var synAck = await ReadLineWithTimeoutAsync(reader, HandshakeTimeoutMs).ConfigureAwait(false);
            if (synAck == null || !synAck.StartsWith("SYN-ACK|", StringComparison.Ordinal))
            {
                Report($"与 {discovered.Ip} 握手失败: {synAck ?? "无响应"}");
                client.Dispose();
                return;
            }

            var parts = synAck.Split('|');
            var androidCode = parts.Length > 1 ? parts[1].Trim() : "";
            var androidName = parts.Length > 2 && parts[2].Trim().Length > 0 ? parts[2].Trim() : discovered.Name;
            if (androidCode.Length == 0 || androidCode != discovered.MachineCode)
            {
                Report("握手失败：设备码不一致");
                client.Dispose();
                return;
            }

            await writer.WriteLineAsync($"ACK|{androidCode}").ConfigureAwait(false);
            var connected = await ReadLineWithTimeoutAsync(reader, HandshakeTimeoutMs).ConfigureAwait(false);
            if (connected == null || !connected.StartsWith("CONNECTED|", StringComparison.Ordinal))
            {
                Report("握手失败：未收到 CONNECTED");
                client.Dispose();
                return;
            }

            var peer = new VerifiedPeer
            {
                MachineCode = androidCode,
                DeviceName = androidName,
                Ip = discovered.Ip,
                VerifiedAt = DateTime.UtcNow,
                LastSeen = DateTime.UtcNow,
                Client = client,
                Reader = reader,
                Writer = writer
            };

            if (_verified.TryGetValue(androidCode, out var previous) && !ReferenceEquals(previous, peer))
            {
                ClosePeer(previous);
            }

            _verified[androidCode] = peer;
            SavePeers();
            PeersChanged?.Invoke();
            Report($"已连接: {androidName} ({discovered.Ip})");

            _ = Task.Run(() => SessionLoopAsync(peer), CancellationToken.None);
        }
        finally
        {
            gate.Release();
        }
    }

    private static async Task<string?> ReadLineWithTimeoutAsync(StreamReader reader, int milliseconds)
    {
        using var cts = new CancellationTokenSource(milliseconds);
        try
        {
            return await reader.ReadLineAsync(cts.Token).ConfigureAwait(false);
        }
        catch
        {
            return null;
        }
    }

    // ================================================================
    //  会话与保活
    // ================================================================
    private async Task SessionLoopAsync(VerifiedPeer peer)
    {
        try
        {
            while (_running && peer.Reader != null)
            {
                var line = await peer.Reader.ReadLineAsync().ConfigureAwait(false);
                if (line == null) break;
                var text = line.Trim();
                if (text.Length == 0) continue;

                peer.LastSeen = DateTime.UtcNow;
                if (text.StartsWith("PING", StringComparison.Ordinal))
                {
                    Send(peer, $"PONG|{_machineCode}|{_deviceName}");
                }
                else if (text.StartsWith("CMD|", StringComparison.Ordinal))
                {
                    var parts = text.Split('|', 3);
                    if (parts.Length >= 3 && IsTrusted(parts[1].Trim()))
                    {
                        var result = _commands.Execute(parts[2].Trim());
                        Send(peer, result.ToProtocol());
                    }
                }
            }
        }
        catch
        {
            // 连接断开，统一在 finally 清理
        }
        finally
        {
            ClosePeer(peer);
            PeersChanged?.Invoke();
        }
    }

    private async Task HeartbeatLoop(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(HeartbeatIntervalMs, token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }

            var now = DateTime.UtcNow;
            foreach (var peer in _verified.Values.ToList())
            {
                if (peer.Client == null || !peer.Client.Connected) continue;

                if ((now - peer.LastSeen).TotalSeconds > PeerTimeoutSeconds)
                {
                    Report($"设备超时下线: {peer.DeviceName}");
                    ClosePeer(peer);
                    continue;
                }

                Send(peer, "PING");
            }

            foreach (var kv in _discovered.ToList())
            {
                if ((now - kv.Value.SeenAt).TotalSeconds > DiscoveryTtlSeconds)
                {
                    _discovered.TryRemove(kv.Key, out _);
                }
            }

            PeersChanged?.Invoke();
        }
    }

    private void Send(VerifiedPeer peer, string line)
    {
        lock (peer.SyncRoot)
        {
            try
            {
                peer.Writer?.WriteLine(line);
                peer.Writer?.Flush();
            }
            catch
            {
                ClosePeer(peer);
            }
        }
    }

    private void ClosePeer(VerifiedPeer peer)
    {
        try { peer.Client?.Close(); } catch { }
        try { peer.Reader?.Dispose(); } catch { }
        try { peer.Writer?.Dispose(); } catch { }
        peer.Client = null;
        peer.Reader = null;
        peer.Writer = null;
    }

    // ================================================================
    //  持久化
    // ================================================================
    private static string StorePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
        "Tether", "peers.json");

    private void SavePeers()
    {
        try
        {
            var directory = Path.GetDirectoryName(StorePath);
            if (!string.IsNullOrEmpty(directory)) Directory.CreateDirectory(directory);

            var data = _verified.Values
                .Select(p => new VerifiedPeer
                {
                    MachineCode = p.MachineCode,
                    DeviceName = p.DeviceName,
                    Ip = p.Ip,
                    VerifiedAt = p.VerifiedAt
                })
                .ToList();

            File.WriteAllText(StorePath, JsonSerializer.Serialize(data));
        }
        catch (Exception ex)
        {
            Report($"保存信任列表失败: {ex.Message}");
        }
    }

    private void LoadPeers()
    {
        try
        {
            if (!File.Exists(StorePath)) return;
            var json = File.ReadAllText(StorePath);
            var peers = JsonSerializer.Deserialize<List<VerifiedPeer>>(json);
            if (peers == null) return;
            foreach (var peer in peers)
            {
                if (string.IsNullOrWhiteSpace(peer.MachineCode)) continue;
                _verified[peer.MachineCode] = peer;
            }
        }
        catch (Exception ex)
        {
            Report($"读取信任列表失败: {ex.Message}");
        }
    }

    // ================================================================
    //  网络工具
    // ================================================================
    public static IEnumerable<string> GetLocalAddresses()
    {
        var result = new List<string>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;

                foreach (var unicast in ni.GetIPProperties().UnicastAddresses)
                {
                    if (unicast.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    var ip = unicast.Address.ToString();
                    if (ip.StartsWith("169.254.")) continue;
                    result.Add(ip);
                }
            }
        }
        catch
        {
            // 忽略枚举失败
        }
        return result.Distinct().ToList();
    }

    public static string GetLocalIPv4()
    {
        var addresses = GetLocalAddresses().ToList();
        var priv = addresses.FirstOrDefault(a =>
            a.StartsWith("192.168.") || a.StartsWith("10.") || a.StartsWith("172."));
        return priv ?? addresses.FirstOrDefault() ?? "127.0.0.1";
    }

    private static string? GetBroadcastAddress(string ip)
    {
        var parts = ip.Split('.');
        if (parts.Length != 4) return null;
        return $"{parts[0]}.{parts[1]}.{parts[2]}.255";
    }

    private static string Sanitize(string value)
    {
        if (string.IsNullOrWhiteSpace(value)) return "PC";
        return value.Replace('|', '-').Replace('\n', ' ').Replace('\r', ' ').Trim();
    }

    private void Report(string message) => Log?.Invoke(message);

    private sealed class DiscoveredPeer
    {
        public string MachineCode { get; set; } = "";
        public string Name { get; set; } = "Android";
        public string Ip { get; set; } = "";
        public DateTime SeenAt { get; set; } = DateTime.UtcNow;
    }
}