using System.Windows;
using MaterialDesignThemes.Wpf;

namespace TetherAgent;

public partial class App : Application
{
    private void Application_Startup(object sender, StartupEventArgs e)
    {
        var paletteHelper = new PaletteHelper();
        var theme = paletteHelper.GetTheme();
        theme.SetBaseTheme(BaseTheme.Dark);
        paletteHelper.SetTheme(theme);
    }
}