using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace TetherAgent.Services;

/// <summary>
/// 屏幕推流服务。
///
/// TCP 5557：客户端先发 HELLO|androidMachineCode|quality，服务端校验信任关系后回
/// OK|width|height，随后持续发送 [4 字节小端长度][JPEG 数据]；
/// 未授权的设备会收到 DENY|reason 并被断开。
///
/// TCP 5558：RES|androidMachineCode|level 用于运行中切换画质。
/// </summary>
public sealed class ScreenStreamService : IDisposable
{
    public const int StreamPort = 5557;
    public const int QualityPort = 5558;

    private const int TargetFps = 20;

    private TcpListener? _streamListener;
    private TcpListener? _qualityListener;
    private CancellationTokenSource? _cts;
    private volatile bool _running;

    private int _defaultLevel = 1;

    /// <summary>由 IdentityService 注入，用于校验请求方是否为已信任设备。</summary>
    public Func<string, bool>? IsTrusted { get; set; }

    public event Action<string>? Log;

    public void Start()
    {
        if (_running) return;
        _running = true;
        _cts = new CancellationTokenSource();

        try
        {
            _streamListener = new TcpListener(IPAddress.Any, StreamPort);
            _streamListener.Start();
        }
        catch (Exception ex)
        {
            Report($"画面端口 {StreamPort} 启动失败: {ex.Message}");
        }

        try
        {
            _qualityListener = new TcpListener(IPAddress.Any, QualityPort);
            _qualityListener.Start();
        }
        catch (Exception ex)
        {
            Report($"画质端口 {QualityPort} 启动失败: {ex.Message}");
        }

        _ = Task.Run(() => AcceptLoopAsync(_streamListener, c => HandleViewerAsync(c), _cts.Token));
        _ = Task.Run(() => AcceptLoopAsync(_qualityListener, c => HandleQualityAsync(c), _cts.Token));

        Report($"画面服务已启动（{StreamPort} / {QualityPort}）");
    }

    public void Stop()
    {
        if (!_running) return;
        _running = false;
        try { _cts?.Cancel(); } catch { }
        try { _streamListener?.Stop(); } catch { }
        try { _qualityListener?.Stop(); } catch { }
        Report("画面服务已停止");
    }

    public void Dispose() => Stop();

    public void SetQuality(int level) => _defaultLevel = Math.Clamp(level, 0, 2);

    private async Task AcceptLoopAsync(TcpListener? listener, Func<TcpClient, Task> handler, CancellationToken token)
    {
        if (listener == null) return;
        while (_running && !token.IsCancellationRequested)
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
                Report($"接受画面连接失败: {ex.Message}");
                continue;
            }

            _ = Task.Run(() => handler(client), CancellationToken.None);
        }
    }

    // ================================================================
    //  画质控制连接
    // ================================================================
    private async Task HandleQualityAsync(TcpClient client)
    {
        try
        {
            using (client)
            {
                client.ReceiveTimeout = 5000;
                using var stream = client.GetStream();
                using var reader = new StreamReader(stream, Encoding.UTF8, false, 512, true);
                using var writer = new StreamWriter(stream, new UTF8Encoding(false), 512, true)
                {
                    AutoFlush = true,
                    NewLine = "\n"
                };

                var line = await reader.ReadLineAsync().ConfigureAwait(false);
                if (string.IsNullOrWhiteSpace(line)) return;

                var parts = line.Trim().Split('|');
                if (parts.Length < 3 || parts[0] != "RES")
                {
                    await writer.WriteLineAsync("ERR|BAD_REQUEST").ConfigureAwait(false);
                    return;
                }

                var code = parts[1].Trim();
                if (IsTrusted?.Invoke(code) != true)
                {
                    await writer.WriteLineAsync("ERR|UNAUTHORIZED").ConfigureAwait(false);
                    return;
                }

                if (!int.TryParse(parts[2], out var level)) level = _defaultLevel;
                SetQuality(level);
                await writer.WriteLineAsync($"OK|{level}").ConfigureAwait(false);
                Report($"画质切换为 {level}（{code}）");
            }
        }
        catch (Exception ex)
        {
            Report($"画质控制异常: {ex.Message}");
        }
    }

    // ================================================================
    //  画面连接
    // ================================================================
    private async Task HandleViewerAsync(TcpClient client)
    {
        try
        {
            using (client)
            {
                client.NoDelay = true;
                client.SendBufferSize = 256 * 1024;
                client.ReceiveTimeout = 5000;

                using var stream = client.GetStream();
                using var reader = new StreamReader(stream, Encoding.UTF8, false, 512, true);
                using var writer = new StreamWriter(stream, new UTF8Encoding(false), 512, true)
                {
                    AutoFlush = true,
                    NewLine = "\n"
                };

                var hello = await ReadLineAsync(reader, 5000).ConfigureAwait(false);
                if (string.IsNullOrWhiteSpace(hello))
                {
                    return;
                }

                var parts = hello.Trim().Split('|');
                if (parts.Length < 2 || parts[0] != "HELLO")
                {
                    await writer.WriteLineAsync("DENY|BAD_REQUEST").ConfigureAwait(false);
                    return;
                }

                var code = parts[1].Trim();
                if (IsTrusted?.Invoke(code) != true)
                {
                    await writer.WriteLineAsync("DENY|UNAUTHORIZED").ConfigureAwait(false);
                    Report($"拒绝未授权画面请求: {code}");
                    return;
                }

                var level = _defaultLevel;
                if (parts.Length > 2 && int.TryParse(parts[2], out var requested))
                {
                    level = Math.Clamp(requested, 0, 2);
                }

                using var session = new CaptureSession(level);
                var header = $"OK|{session.Width}|{session.Height}\n";
                var headerBytes = Encoding.UTF8.GetBytes(header);
                await stream.WriteAsync(headerBytes, 0, headerBytes.Length).ConfigureAwait(false);
                await stream.FlushAsync().ConfigureAwait(false);

                Report($"开始推流 → {code}（{session.Width}x{session.Height}）");

                var interval = 1000 / TargetFps;
                var stopwatch = System.Diagnostics.Stopwatch.StartNew();

                while (_running && client.Connected)
                {
                    var frame = session.CaptureJpeg();
                    if (frame == null)
                    {
                        await Task.Delay(50).ConfigureAwait(false);
                        continue;
                    }

                    var length = BitConverter.GetBytes(frame.Length);
                    await stream.WriteAsync(length, 0, 4).ConfigureAwait(false);
                    await stream.WriteAsync(frame, 0, frame.Length).ConfigureAwait(false);
                    await stream.FlushAsync().ConfigureAwait(false);

                    var elapsed = (int)stopwatch.ElapsedMilliseconds;
                    var wait = interval - elapsed;
                    if (wait > 0) await Task.Delay(wait).ConfigureAwait(false);
                    stopwatch.Restart();
                }
            }
        }
        catch (Exception ex)
        {
            if (_running) Report($"画面连接结束: {ex.Message}");
        }
    }

    private static async Task<string?> ReadLineAsync(StreamReader reader, int milliseconds)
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

    private void Report(string message) => Log?.Invoke(message);

    // ================================================================
    //  截屏 + 缩放 + 编码
    // ================================================================
    private sealed class CaptureSession : IDisposable
    {
        private readonly Rectangle _source;
        private readonly Bitmap _full;
        private readonly Bitmap _scaled;
        private readonly Graphics _graphics;
        private readonly EncoderParameters _encoderParams;
        private readonly ImageCodecInfo _jpegCodec;

        public int Width { get; }
        public int Height { get; }

        public CaptureSession(int level)
        {
            var screen = Screen.PrimaryScreen;
            _source = screen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);

            var (targetWidth, targetHeight) = level switch
            {
                0 => Fit(_source.Width, _source.Height, 1280),
                1 => Fit(_source.Width, _source.Height, 1920),
                _ => (_source.Width, _source.Height)
            };

            Width = targetWidth;
            Height = targetHeight;

            _full = new Bitmap(_source.Width, _source.Height, PixelFormat.Format32bppArgb);
            _scaled = new Bitmap(Width, Height, PixelFormat.Format32bppArgb);
            _graphics = Graphics.FromImage(_scaled);
            _graphics.InterpolationMode = InterpolationMode.HighQualityBilinear;
            _graphics.PixelOffsetMode = PixelOffsetMode.HighQuality;
            _graphics.SmoothingMode = SmoothingMode.HighQuality;

            _jpegCodec = ImageCodecInfo.GetImageEncoders()
                .First(c => c.FormatID == ImageFormat.Jpeg.Guid);

            var quality = level switch
            {
                0 => 60L,
                1 => 75L,
                _ => 85L
            };
            _encoderParams = new EncoderParameters(1);
            _encoderParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, quality);
        }

        private static (int, int) Fit(int width, int height, int maxWidth)
        {
            if (width <= maxWidth) return (width, height);
            var ratio = (double)maxWidth / width;
            return (maxWidth, Math.Max(2, (int)(height * ratio)));
        }

        public byte[]? CaptureJpeg()
        {
            try
            {
                using (var g = Graphics.FromImage(_full))
                {
                    g.CopyFromScreen(_source.X, _source.Y, 0, 0, _source.Size, CopyPixelOperation.SourceCopy);
                }

                _graphics.DrawImage(_full, new Rectangle(0, 0, Width, Height));

                using var ms = new MemoryStream(256 * 1024);
                _scaled.Save(ms, _jpegCodec, _encoderParams);
                return ms.ToArray();
            }
            catch
            {
                return null;
            }
        }

        public void Dispose()
        {
            _graphics.Dispose();
            _full.Dispose();
            _scaled.Dispose();
            _encoderParams.Dispose();
        }
    }
}
