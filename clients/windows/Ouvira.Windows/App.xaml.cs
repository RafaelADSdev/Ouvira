using System.Windows;
using System.Windows.Media;

namespace Ouvira.Windows;

public partial class App : Application
{
    public static void ApplyTheme(string theme)
    {
        var res = Current.Resources;
        switch (theme)
        {
            case "amoled":
                SetBrush(res, "BgBase", "#000000");
                SetBrush(res, "BgSurface", "#0D0C13");
                SetBrush(res, "BgSurface2", "#161421");
                SetBrush(res, "BgTint", "#19171F");
                SetBrush(res, "AccentPrimary", "#BCA8FF");
                SetBrush(res, "AccentGlyph", "#21163E");
                SetBrush(res, "TextMain", "#FAF9FF");
                SetBrush(res, "TextDim", "#BEBCCD");
                SetBrush(res, "BorderMuted", "#26FFFFFF");
                break;

            case "claro":
                SetBrush(res, "BgBase", "#FAF8FF");
                SetBrush(res, "BgSurface", "#FFFFFF");
                SetBrush(res, "BgSurface2", "#F3EFFC");
                SetBrush(res, "BgTint", "#E9E1FB");
                SetBrush(res, "AccentPrimary", "#5D3AA2");
                SetBrush(res, "AccentGlyph", "#FFFFFF");
                SetBrush(res, "TextMain", "#1A1824");
                SetBrush(res, "TextDim", "#60596F");
                SetBrush(res, "BorderMuted", "#24231944");
                break;

            default:
                SetBrush(res, "BgBase", "#101016");
                SetBrush(res, "BgSurface", "#171622");
                SetBrush(res, "BgSurface2", "#211F31");
                SetBrush(res, "BgTint", "#312D47");
                SetBrush(res, "AccentPrimary", "#BCA8FF");
                SetBrush(res, "AccentGlyph", "#21163E");
                SetBrush(res, "TextMain", "#F7F6FF");
                SetBrush(res, "TextDim", "#B2B0C1");
                SetBrush(res, "BorderMuted", "#26FFFFFF");
                break;
        }
    }

    private static void SetBrush(ResourceDictionary res, string key, string hex)
    {
        res[key] = new SolidColorBrush((Color)ColorConverter.ConvertFromString(hex));
    }
}
