package density;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.text.*;
import java.math.RoundingMode;

/** Golden-file modes plus an allocation budget for repeated-value ASC export. */
public final class AsciiWriterTest {
    private static Path root;
    private static Grid floats(final int rows,final int columns) {
        return new Grid(new GridDimension(70,-15,0.125,rows,columns),"float-values") {
            final float[] values={0,-0f,Float.MIN_VALUE,Float.MAX_VALUE,0.12345678f,0.12345671f,1e-5f,100,Float.NaN,Float.POSITIVE_INFINITY};
            public boolean hasData(int r,int c) { return (r+c)%13!=0; }
            public float eval(int r,int c) { return values[(r*columns+c)%values.length]; }
        };
    }
    private static void goldenFiles() throws Exception {
        new GridWriter(floats(8,20),root.resolve("floats.asc").toString()).writeAll();
        Grid integers=new GridInt(new GridDimension(0,0,1,2,5),"int-values") {
            public boolean hasData(int r,int c) { return c!=4; }
            public int evalInt(int r,int c) { return new int[]{0,-1,16777217,Integer.MAX_VALUE,0}[c]; }
        };
        new GridWriter(integers,root.resolve("ints.asc").toString()).writeAll();
        GridWriter partial=new GridWriter(floats(1,5),root.resolve("partial.asc").toString());
        partial.write(0,0); partial.write(0,1); partial.close();
        GridWriter custom=new GridWriter(floats(2,8),root.resolve("custom.asc").toString());
        custom.nf=new DecimalFormat("0.000") {
            int count;
            @Override public StringBuffer format(double value,StringBuffer text,FieldPosition position) {
                super.format(value,text,position); return text.append('#').append(++count);
            }
        };
        custom.writeAll();
        Grid ones=new Grid(new GridDimension(0,0,1,1,4),"mutable-format") {
            public boolean hasData(int r,int c) { return true; }
            public float eval(int r,int c) { return c==0 ? 1f : 1.2345678f; }
        };
        GridWriter always=new GridWriter(ones,root.resolve("separator.asc").toString());
        ((DecimalFormat)always.nf).setDecimalSeparatorAlwaysShown(true);
        always.writeAll();
        if (!Files.readAllLines(root.resolve("separator.asc")).get(6).startsWith("1.E0 "))
            throw new AssertionError("Explicit decimal separator must be honored");
        GridWriter changing=new GridWriter(ones,root.resolve("mutating.asc").toString());
        changing.write(0,0);
        changing.nf.setRoundingMode(RoundingMode.DOWN); changing.write(0,1);
        ((DecimalFormat)changing.nf).applyPattern("0.00"); changing.write(0,2);
        ((DecimalFormat)changing.nf).applyPattern("0.#####E0");
        changing.nf.setRoundingMode(RoundingMode.HALF_EVEN); changing.write(0,3); changing.close();
        if (!Files.readAllLines(root.resolve("mutating.asc")).get(6).equals("1E0 1.23456E0 1.23 1.23457E0"))
            throw new AssertionError("Formatter changes within the same row must be honored");
        final int[] state={-1,0,0};
        Grid prediction=new Grid(new GridDimension(0,0,1,3,6),"prediction") {
            public boolean hasData(int r,int c) { state[0]=r*6+c; return state[0]%5!=0; }
            public float eval(int r,int c) { state[1]++; return (r*6+c)/20f; }
        };
        Grid clamping=new Grid(prediction.getDimension(),"clamping") {
            public boolean hasData(int r,int c) { if(state[0]!=r*6+c) throw new AssertionError("Prediction/clamping cell order changed"); return state[0]%5!=0; }
            public float eval(int r,int c) { state[2]++; return (r*6+c)/200f; }
        };
        GridWriter.writeGrids(new Grid[]{prediction,clamping},new String[]{root.resolve("prediction.asc").toString(),root.resolve("clamping.asc").toString()},false);
        if(state[1]!=14 || state[2]!=14) throw new AssertionError("Pixel evaluation count changed");
    }
    private static long allocated(Object bean,Method method) throws Exception {
        return ((Long)method.invoke(bean,Thread.currentThread().getId())).longValue();
    }
    private static void allocationBudget() throws Exception {
        Class<?> api=Class.forName("com.sun.management.ThreadMXBean");
        Object bean=ManagementFactory.getThreadMXBean();
        api.getMethod("setThreadAllocatedMemoryEnabled",boolean.class).invoke(bean,true);
        Method bytes=api.getMethod("getThreadAllocatedBytes",long.class);
        Grid repeated=new Grid(new GridDimension(0,0,1,500,500),"repeated") {
            public boolean hasData(int r,int c) { return true; }
            public float eval(int r,int c) { return 0.12345678f; }
        };
        new GridWriter(repeated,root.resolve("warmup.asc").toString()).writeAll();
        long start=allocated(bean,bytes);
        new GridWriter(repeated,root.resolve("measured.asc").toString()).writeAll();
        double perCell=(allocated(bean,bytes)-start)/250000.0;
        System.out.println("ASC allocated bytes/cell="+perCell);
        if(perCell>=192) throw new AssertionError("Repeated-value ASC export must allocate under 192 bytes/cell, observed "+perCell);
    }
    public static void main(String[] args) throws Exception {
        root=args.length>1 ? Paths.get(args[1]) : Paths.get("build","ascii-writer-test-"+System.nanoTime());
        Files.createDirectories(root);
        goldenFiles();
        if(args.length==0 || !args[0].equals("oracle")) allocationBudget();
        System.out.println("AsciiWriterTest: passed; "+root);
    }
}
