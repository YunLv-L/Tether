using System;
using System.IO;
using System.Linq;
using System.Net.NetworkInformation;
using System.Security.Cryptography;
using System.Text;
using Microsoft.Win32;

namespace TetherAgent.Services;

/// <summary>
/// 生成稳定的 16 位设备码。
///
/// 关键点：结果必须跨重启保持一致，否则手机会把每次启动的 PC 当成新设备。
/// 因此优先使用 MachineGuid（系统安装时生成且唯一），并把最终结果落盘缓存。
/// </summary>
public static class MachineCodeGenerator
{
    private static string StorePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
        "Tether", "machine.id");

    public static string Generate()
    {
        var cached = ReadCached();
        if (!string.IsNullOrEmpty(cached)) return cached;

        var code = Compute();
        WriteCached(code);
        return code;
    }

    private static string ReadCached()
    {
        try
        {
            if (!File.Exists(StorePath)) return "";
            var value = File.ReadAllText(StorePath).Trim();
            return value.Length == 16 ? value : "";
        }
        catch
        {
            return "";
        }
    }

    private static void WriteCached(string code)
    {
        try
        {
            var directory = Path.GetDirectoryName(StorePath);
            if (!string.IsNullOrEmpty(directory)) Directory.CreateDirectory(directory);
            File.WriteAllText(StorePath, code);
        }
        catch
        {
            // 缓存失败不影响本次运行
        }
    }

    private static string Compute()
    {
        try
        {
            var info = new StringBuilder();

            string guid = SafeRegistry(@"HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Cryptography", "MachineGuid");
            info.Append(guid);

            info.Append(SafeRegistry(
                @"HKEY_LOCAL_MACHINE\HARDWARE\DESCRIPTION\System\CentralProcessor\0",
                "ProcessorNameString"));

            info.Append(SafeRegistry(
                @"HKEY_LOCAL_MACHINE\HARDWARE\DESCRIPTION\System\BIOS",
                "BaseBoardProduct"));

            try
            {
                var physical = NetworkInterface.GetAllNetworkInterfaces()
                    .Where(n => n.NetworkInterfaceType != NetworkInterfaceType.Loopback &&
                                n.NetworkInterfaceType != NetworkInterfaceType.Tunnel)
                    .Select(n => n.GetPhysicalAddress()?.ToString())
                    .FirstOrDefault(mac => !string.IsNullOrWhiteSpace(mac) && mac != "000000000000");
                info.Append(physical ?? "");
            }
            catch
            {
                // 网卡枚举失败可忽略
            }

            if (info.Length == 0) info.Append(Environment.MachineName);

            using var sha = SHA256.Create();
            var hash = sha.ComputeHash(Encoding.UTF8.GetBytes(info.ToString()));
            return Convert.ToBase64String(hash)
                .Replace("/", "_")
                .Replace("+", "-")
                .Replace("=", "")
                .Substring(0, 16);
        }
        catch
        {
            return Guid.NewGuid().ToString("N").Substring(0, 16);
        }
    }

    private static string SafeRegistry(string path, string name)
    {
        try
        {
            return Registry.GetValue(path, name, "")?.ToString() ?? "";
        }
        catch
        {
            return "";
        }
    }
}
