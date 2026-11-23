package density;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

/** Exact HALF_EVEN rounding of Float32 to the legacy 0.#####E0 pattern. */
final class ExactScientificFormatter {
    private static final long[] FIVE=new long[28], MAX_MANTISSA=new long[28];
    private static final double[] TEN=new double[86];
    static {
        FIVE[0]=1;
        for(int n=1;n<FIVE.length;n++) FIVE[n]=FIVE[n-1]*5;
        for(int n=0;n<FIVE.length;n++) MAX_MANTISSA[n]=Long.MAX_VALUE/FIVE[n];
        for(int n=0;n<TEN.length;n++) TEN[n]=Double.parseDouble("1e"+(n-46));
    }
    private ExactScientificFormatter() {}

    private static final ThreadLocal<DecimalFormat> FALLBACK = ThreadLocal.withInitial(() ->
            new DecimalFormat("0.#####E0", DecimalFormatSymbols.getInstance(Locale.US)));

    /** Float32 obtained from the characters of a legacy scientific ASC value. */
    static float round(float value) {
        if (value == 0f || !Float.isFinite(value)) return value;
        long decimal = decimal(value);
        if (decimal < 0) return Float.parseFloat(FALLBACK.get().format(value));
        int exponent = ((int) decimal & 127) - 46;
        float rounded = (float) ((decimal >>> 7) * TEN[exponent + 41]);
        return Math.copySign(rounded, value);
    }

    /** Returns false without appending if the exact integer calculation cannot fit. */
    static boolean append(float value,StringBuilder output) {
        int bits=Float.floatToRawIntBits(value), absolute=bits&0x7fffffff;
        if(absolute>=0x7f800000) return false;
        if(absolute==0) {
            if(bits<0) output.append('-');
            output.append("0E0"); return true;
        }
        long decimal = decimal(value);
        if (decimal < 0) return false;
        int exponent = ((int) decimal & 127) - 46;
        if(bits<0) output.append('-');
        int number=(int)(decimal >>> 7);
        output.append((char)('0'+number/100000));
        int fraction=number%100000;
        if(fraction!=0) {
            int divisor=10000;
            while(fraction%10==0) { fraction/=10; divisor/=10; }
            output.append('.');
            while(divisor!=0) {
                output.append((char)('0'+fraction/divisor));
                fraction%=divisor; divisor/=10;
            }
        }
        output.append('E').append(exponent);
        return true;
    }

    private static long decimal(float value) {
        int absolute = Float.floatToRawIntBits(value) & 0x7fffffff;
        int exponentBits=absolute>>>23;
        int mantissa=absolute&0x7fffff;
        int binaryExponent=exponentBits==0 ? -149 : exponentBits-150;
        if(exponentBits!=0) mantissa|=0x800000;
        int zeros=Integer.numberOfTrailingZeros(mantissa);
        mantissa>>>=zeros; binaryExponent+=zeros;
        int floorBinary=31-Integer.numberOfLeadingZeros(mantissa)+binaryExponent;
        int exponent=(floorBinary*1233)>>12;
        double magnitude=Float.intBitsToFloat(absolute);
        while(magnitude<TEN[exponent+46]) exponent--;
        while(magnitude>=TEN[exponent+47]) exponent++;
        int power=5-exponent;
        if(power<0 || power>=FIVE.length || mantissa>MAX_MANTISSA[power]) return -1;
        long numerator=mantissa*FIVE[power], rounded;
        int shift=binaryExponent+power;
        if(shift>=0) {
            if(shift>=63 || numerator>(Long.MAX_VALUE>>>shift)) return -1;
            rounded=numerator<<shift;
        } else {
            int right=-shift;
            if(right>=63) return -1;
            rounded=numerator>>>right;
            long remainder=numerator-(rounded<<right), halfway=1L<<(right-1);
            if(remainder>halfway || (remainder==halfway && (rounded&1)!=0)) rounded++;
        }
        if(rounded<100000 || rounded>1000000) return -1;
        if(rounded==1000000) { rounded=100000; exponent++; }
        return (rounded << 7) | (exponent + 46);
    }
}
