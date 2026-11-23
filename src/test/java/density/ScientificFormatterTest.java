package density;

import java.lang.reflect.Method;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;
import java.util.Random;

/** Exact DecimalFormat oracle, including every six-digit x.5 halfway case. */
public final class ScientificFormatterTest {
    static Method append;
    static final DecimalFormat reference=new DecimalFormat("0.#####E0",DecimalFormatSymbols.getInstance(Locale.US));
    static final StringBuilder output=new StringBuilder();
    static int accepted, fallback;
    static void compare(float value) throws Exception {
        output.setLength(0);
        boolean handled=(Boolean)append.invoke(null,value,output);
        if(!handled) {
            fallback++;
            if(output.length()!=0) throw new AssertionError("Fallback partially wrote output");
            return;
        }
        accepted++;
        String wanted=reference.format(value);
        if(!wanted.contentEquals(output)) throw new AssertionError("bits="+Integer.toHexString(Float.floatToRawIntBits(value))+" value="+value+" expected="+wanted+" actual="+output);
    }
    public static void main(String[] args) throws Exception {
        Class<?> type;
        try { type=Class.forName("density.ExactScientificFormatter"); }
        catch(ClassNotFoundException missing) { throw new AssertionError("Exact six-digit formatter must exist",missing); }
        append=type.getDeclaredMethod("append",float.class,StringBuilder.class); append.setAccessible(true);
        for(float value:new float[]{0f,-0f,Float.MIN_VALUE,-Float.MIN_VALUE,Float.MIN_NORMAL,Float.MAX_VALUE,Float.NaN,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY}) compare(value);
        for(int exponent=-45;exponent<=38;exponent++) {
            float value=Float.parseFloat("1e"+exponent);
            compare(value);compare(-value);
            compare(Math.nextAfter(value,Double.NEGATIVE_INFINITY));
            compare(Math.nextAfter(value,Double.POSITIVE_INFINITY));
        }
        for(int value=100000;value<1000000;value++) compare(value+0.5f);
        Random random=new Random(0x5c1e17fL);
        for(int n=0;n<1000000;n++) compare(Float.intBitsToFloat(random.nextInt()));
        for(int n=0;n<250000;n++) compare((float)(1-Math.exp(-Math.exp(random.nextDouble()*80-50))));
        if(accepted<1000000) throw new AssertionError("Fast path not adequately exercised");
        System.out.println("ScientificFormatterTest: "+accepted+" exact oracle matches; "+fallback+" safe delegate fallbacks");
    }
}
