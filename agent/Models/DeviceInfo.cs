using System;
using System.ComponentModel;
using System.Runtime.CompilerServices;

namespace TetherAgent.Models;

/// <summary>界面展示用的设备信息。</summary>
public class DeviceInfo : INotifyPropertyChanged
{
    private string _name = "未知设备";
    private string _ip = "";
    private bool _isOnline;
    private bool _isVerified;
    private DateTime _lastSeen = DateTime.UtcNow;

    public string Id { get; set; } = "";
    public string MachineCode { get; set; } = "";

    public string Name
    {
        get => _name;
        set => Set(ref _name, value);
    }

    public string Ip
    {
        get => _ip;
        set => Set(ref _ip, value);
    }

    public bool IsOnline
    {
        get => _isOnline;
        set
        {
            if (Set(ref _isOnline, value)) OnPropertyChanged(nameof(StatusText));
        }
    }

    public bool IsVerified
    {
        get => _isVerified;
        set => Set(ref _isVerified, value);
    }

    public DateTime LastSeen
    {
        get => _lastSeen;
        set => Set(ref _lastSeen, value);
    }

    public string StatusText => IsOnline ? "在线" : "离线";

    public event PropertyChangedEventHandler? PropertyChanged;

    private bool Set<T>(ref T field, T value, [CallerMemberName] string? name = null)
    {
        if (Equals(field, value)) return false;
        field = value;
        OnPropertyChanged(name);
        return true;
    }

    private void OnPropertyChanged(string? name)
        => PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(name));
}
