using System;
using System.Diagnostics;
using System.Runtime.InteropServices;

namespace TetherAgent.Services;

/// <summary>指令执行结果。</summary>
public record CommandResult(bool Ok, string Message)
{
    public string ToProtocol() => $"RESULT|{(Ok ? "ok" : "err")}|{Message}";
}

/// <summary>
/// 白名单式的电源/会话指令执行器。
/// 只接受固定动词，避免被任意命令注入。
/// </summary>
public class CommandService
{
    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool LockWorkStation();

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern bool SetSuspendState(bool hibernate, bool forceCritical, bool disableWakeEvent);

    public CommandResult Execute(string command)
    {
        var verb = (command ?? "").Trim().ToLowerInvariant();
        try
        {
            switch (verb)
            {
                case "lock":
                    return LockWorkStation()
                        ? new CommandResult(true, "已锁定")
                        : new CommandResult(false, "锁定失败（可能被策略拦截）");

                case "sleep":
                    // 挂起成功后进程会被冻结，先把响应回给手机
                    return SetSuspendState(false, false, false)
                        ? new CommandResult(true, "正在进入睡眠")
                        : new CommandResult(false, "睡眠失败");

                case "shutdown":
                    Process.Start(new ProcessStartInfo("shutdown", "/s /t 5 /c \"Tether 远程关机\"")
                    {
                        UseShellExecute = false,
                        CreateNoWindow = true
                    });
                    return new CommandResult(true, "将在 5 秒后关机");

                case "cancel":
                    Process.Start(new ProcessStartInfo("shutdown", "/a")
                    {
                        UseShellExecute = false,
                        CreateNoWindow = true
                    });
                    return new CommandResult(true, "已取消关机计划");

                default:
                    return new CommandResult(false, $"不支持的指令: {verb}");
            }
        }
        catch (Exception ex)
        {
            return new CommandResult(false, $"执行失败: {ex.Message}");
        }
    }
}
