package app.pocketrig;

import java.util.Locale;

/** Two-language strings: Russian for ru/uk/be phones, English for everyone else. */
final class L {
    static final boolean RU;
    static final Locale LOCALE;          // for dates: Russian, or the phone's own language
    static {
        String l = Locale.getDefault().getLanguage();
        RU = l.equals("ru") || l.equals("uk") || l.equals("be");
        LOCALE = RU ? new Locale("ru") : Locale.getDefault();
    }

    private L() { }

    static String t(String ru, String en) { return RU ? ru : en; }
}
