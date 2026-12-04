using System.Windows;

namespace TetherAgent;

public partial class App : Application
{
    private void Application_Startup(object sender, StartupEventArgs e)
    {
        // 主题在 App.xaml 中已经合并 MaterialDesignTheme.Dark，这里无需再切换，
        // 避免 PaletteHelper 在启动阶段与 XAML 初始化竞争。
    }
}
