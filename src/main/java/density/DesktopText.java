package density;

import java.util.Locale;

/** Shared desktop messages for the interface and input discovery. */
public final class DesktopText {
    private DesktopText() {}

    public static String text(String english, String chinese) {
        return "zh".equals(Locale.getDefault(Locale.Category.DISPLAY).getLanguage()) ? chinese : english;
    }
}
