package density.backend;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Lossless argument transport between the desktop, CLI, and local worker JVMs. */
public final class JvmArguments {
    private static final String PROPERTY = "density.maxent.encodedArguments";
    public static final String JVM_OPTION = "-D" + PROPERTY + "=true";

    private JvmArguments() {}

    public static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    static String decode(String value) {
        return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }

    static boolean encoded() {
        return Boolean.getBoolean(PROPERTY);
    }

    public static String[] decode(String[] args) {
        if (!encoded()) return args;
        String[] decoded = new String[args.length];
        for (int index = 0; index < args.length; index++) decoded[index] = decode(args[index]);
        return decoded;
    }
}
