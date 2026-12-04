using System;
using System.IO;
using System.Net.Sockets;
using System.Text.Json.Serialization;

namespace TetherAgent.Models;

/// <summary>已完成身份握手并保持长连接的手机端。</summary>
public class VerifiedPeer
{
    public string MachineCode { get; set; } = "";
    public string DeviceName { get; set; } = "";
    public string Ip { get; set; } = "";
    public DateTime VerifiedAt { get; set; } = DateTime.UtcNow;

    [JsonIgnore]
    public DateTime LastSeen { get; set; } = DateTime.UtcNow;

    [JsonIgnore]
    public TcpClient? Client { get; set; }

    [JsonIgnore]
    public StreamReader? Reader { get; set; }

    [JsonIgnore]
    public StreamWriter? Writer { get; set; }

    [JsonIgnore]
    public bool IsOnline => Client?.Connected == true;

    [JsonIgnore]
    public object SyncRoot { get; } = new();

    public DeviceInfo ToDeviceInfo()
    {
        return new DeviceInfo
        {
            Id = MachineCode,
            Name = string.IsNullOrWhiteSpace(DeviceName) ? "Android" : DeviceName,
            Ip = Ip,
            MachineCode = MachineCode,
            IsOnline = IsOnline,
            IsVerified = true,
            LastSeen = LastSeen
        };
    }
}
