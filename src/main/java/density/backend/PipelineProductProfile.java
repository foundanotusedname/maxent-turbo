package density.backend;

import density.MatrixKernel;
import java.util.*;

/** Numeric rules of the native float profile and of the existing NumPy UInt16 pipeline. */
strictfp enum PipelineProductProfile {
    NATIVE, LEGACY;

    static PipelineProductProfile parse(Object value, String scale) {
        if (value == null || "native-float32".equals(value)) return NATIVE;
        if ("legacy-uint16".equals(value)) {
            if (!"cloglog".equals(scale)) throw new IllegalArgumentException("legacy-uint16 requires cloglog outputScale");
            return LEGACY;
        }
        throw new IllegalArgumentException("Unknown productProfile: " + value);
    }

    float prediction(float value) { return this == LEGACY ? MatrixKernel.legacyAscValue(value) : value; }

    boolean suitable(float value, double threshold) {
        return this == LEGACY ? value >= (float) threshold : value >= threshold;
    }

    static int scaledUInt16(float value) {
        return (int) Math.rint(Math.max(0f, Math.min(1f, value)) * 10000f);
    }

    static float mean(float[][] values, boolean[][] valid, int cell) {
        float sum = 0;
        int count = 0;
        float single = Float.NaN;
        for (int i = 0; i < values.length; i++) {
            if (valid[i][cell] && Float.isFinite(values[i][cell])) {
                single = values[i][cell];
                sum += single;
                count++;
            }
        }
        return count == 1 ? single : count == 0 ? Float.NaN : sum / count;
    }

    static float std(float[][] values, boolean[][] valid, int cell, float mean) {
        if (!Float.isFinite(mean)) return Float.NaN;
        float sum = 0;
        int count = 0;
        for (int i = 0; i < values.length; i++) {
            if (valid[i][cell] && Float.isFinite(values[i][cell])) {
                float residual = values[i][cell] - mean;
                sum += residual * residual;
                count++;
            }
        }
        return (float) Math.sqrt(sum / count);
    }

    Map<String,String> tags() {
        Map<String,String> tags = new LinkedHashMap<String,String>();
        if (this == LEGACY) {
            tags.put("scale_factor", "0.0001");
            tags.put("scaled_min", "0");
            tags.put("scaled_max", "1");
            tags.put("uint16_nodata", "65535");
        }
        return tags;
    }

    GridGeometry outputGrid(GridGeometry source) {
        if (this == NATIVE) return source;
        if (source.xShear != 0 || source.yShear != 0 || source.xScale <= 0 || source.yScale >= 0
                || Math.abs(source.xScale + source.yScale) > 1e-10 * source.xScale)
            throw new IllegalArgumentException("legacy-uint16 requires the square north-up grid supported by the original ASC pipeline");
        // AAIGrid stores xllcorner, yllcorner, and cellsize as twelve decimal places.
        double size = asciiCoordinate(source.xScale);
        double west = asciiCoordinate(source.originX);
        double south = asciiCoordinate(source.originY + source.height * source.yScale);
        return new GridGeometry(source.width, source.height, west, size, 0,
                south + source.height * size, 0, -size, source.epsg, source.projected, false);
    }

    private static double asciiCoordinate(double value) {
        return Double.parseDouble(String.format(Locale.ROOT, "%.12f", value));
    }
}
