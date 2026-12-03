/*
Copyright (c) 2016 Steven Phillips, Miro Dudik and Rob Schapire

Permission is hereby granted, free of charge, to any person obtaining
a copy of this software and associated documentation files (the
"Software"), to deal in the Software without restriction, including
without limitation the rights to use, copy, modify, merge, publish,
distribute, sublicense, and/or sell copies of the Software, and to
permit persons to whom the Software is furnished to do so, subject to
the following conditions: 

The above copyright notice and this permission notice shall be
included in all copies or substantial portions of the Software. 

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE. 
*/

package density;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import gnu.getopt.*;

public class AvgStderr {
    HashMap gridMap = new HashMap(); 
    double linearPredictorNormalizer, densityNormalizer;
    int numPointsForNormalizer;
    String gridDir;
    GridSet gs = null;
    boolean didClamp, wroteLowerci;
    static boolean averagesOnly=false;
    String suffix="mxe", species="";
    GridDimension dim;
    double lowercifrac = 0.95;
    Params params;
    Layer[] needLayers;

    boolean wroteLowerci() { return wroteLowerci; }

    public AvgStderr(Params params, Layer[] layers) { 
	this.params = params; 
	this.needLayers = layers;
    }

    public static void main(String args[]) {
	String usage = "Usage: density.AvgStderr grid1 grid2 ... outPrefix suffix, or density.AvgStderr -l outdir species n gridDir outPrefix suffix";
	int c;
	Getopt g = new Getopt("AvgStderr", args, "la");
	boolean lambdas = false;
	while ((c=g.getopt()) != -1) {
	    switch(c) {
	    case 'l': lambdas = true; break;
	    case 'a': averagesOnly = true; break;
	    default: System.out.println(usage); System.exit(0);
	    }
	}
	int arg0 = g.getOptind();
	int nargs = args.length-arg0;
	if (nargs < 4 || lambdas && nargs < 6) {
	    System.out.println(usage);
	    System.exit(0);
	}
	try {
	    if (lambdas) {
		new AvgStderr(new Params(), null).process(args[arg0], args[arg0+1], Integer.parseInt(args[arg0+2]), args[arg0+3], args[arg0+4], args[arg0+5]);
	    }
	    else {
		int num = nargs-2;
		String[] gridFiles = new String[num];
		String outPrefix = args[arg0 + num];
		String suffix = args[arg0 + num+1];
		if (!suffix.startsWith(".")) suffix = "." + suffix;
		AvgStderr avgstderr = new AvgStderr(new Params(), null);
		avgstderr.suffix = suffix;
		for (int i=0; i<num; i++)
		    gridFiles[i] = args[arg0 + i];
		avgstderr.go(gridFiles, outPrefix);
	    }
	}
	catch (IOException e) {
	    System.out.println("Error: " + e.toString());
	    System.exit(1);
	}
    }

    void process(String outdir, String species, int n, String gridDir, String outPrefix, String suffix) throws IOException {
	if (!suffix.startsWith(".")) suffix = "." + suffix;
	this.suffix = suffix;
	this.species = species;
	int useThreads = params == null ? 1 : Math.max(1, params.getint("threads"));
	boolean tryParallel = useThreads > 1 && n > 1 && gridDir != null && !new File(gridDir).isFile();
	Grid[] grids = new Grid[n];
	Project[] projects = new Project[n];
	for (int i=0; i<n; i++) {
	    String lambdafile = new File(outdir, species+"_"+i+".lambdas").getPath();
	    projects[i] = new Project(params);
	    projects[i].needLayers = needLayers;
	    projects[i].gridMap = projects[0].gridMap;  // use same grids
	    if (tryParallel) projects[i].bufferFeatures = true;
	    grids[i] = tryParallel
		    ? projects[i].projectGridForFile(lambdafile, gridDir, false)[0]
		    : projects[i].projectGrid(lambdafile, gridDir)[0];
	}
	if (tryParallel && canRunParallel(projects[0], grids)) {
	    processParallel(projects[0], grids, outPrefix, outdir, useThreads);
	} else {
	    process(grids, outPrefix, outdir);
	}
	//	for (int i=0; i<n; i++)
	projects[0].close();  // close the input grids
    }

    private static boolean canRunParallel(Project rootProject, Grid[] grids) {
	if (rootProject.priorDistribution != null || rootProject.gridMap.isEmpty()) return false;
	for (Object g : rootProject.gridMap.values()) {
	    if (!(g instanceof LazyGrid)) return false;
	}
	for (Grid g : grids) {
	    if (!(g instanceof PredictionKernel)) return false;
	}
	return grids[0].getDimension().getnrows() > 1;
    }

    private void processParallel(Project rootProject, Grid[] grids, String outPrefix, String outDir, int useThreads) throws IOException {
	Utils.reportDoing("Creating average grid, stddev grid etc.");
	final int numg = grids.length;
	dim = grids[0].getDimension();
	final int nr = dim.getnrows(), nc = dim.getncols();
	final String prefix = new File(outDir, outPrefix).getPath();

	wroteLowerci = true;
	int numOutputs = 6;
	if (averagesOnly) {
	    numOutputs = 1;
	} else if (numg < 1 / (1.0 - lowercifrac)) {
	    numOutputs = 5;
	    wroteLowerci = false;
	}
	final String[] names = new String[] { "avg", "stddev", "min", "max", "median", "lowerci" };
	final Grid[] stubs = new Grid[numOutputs];
	final String[] filenames = new String[numOutputs];
	for (int i = 0; i < numOutputs; i++) {
	    stubs[i] = new Grid(dim, species + " " + names[i]) {
		@Override public float eval(int r, int c) { return 0f; }
		@Override public boolean hasData(int r, int c) { return false; }
	    };
	    filenames[i] = prefix + "_" + names[i] + suffix;
	}

	final List<LazyGrid> uniqueGrids = new ArrayList<LazyGrid>();
	final Map<String, Integer> nameToUnique = new LinkedHashMap<String, Integer>();
	for (Object entryObj : rootProject.gridMap.entrySet()) {
	    Map.Entry<?,?> entry = (Map.Entry<?,?>) entryObj;
	    String name = (String) entry.getKey();
	    LazyGrid grid = (LazyGrid) entry.getValue();
	    nameToUnique.put(name, uniqueGrids.size());
	    uniqueGrids.add(grid);
	}
	final int uniqueCount = uniqueGrids.size();
	final PredictionKernel[] kernels = new PredictionKernel[numg];
	final int[][] modelVarUnique = new int[numg][];
	for (int m = 0; m < numg; m++) {
	    kernels[m] = (PredictionKernel) grids[m];
	    String[] vnames = kernels[m].variableNames();
	    modelVarUnique[m] = new int[vnames.length];
	    for (int v = 0; v < vnames.length; v++) {
		modelVarUnique[m][v] = nameToUnique.get(vnames[v]).intValue();
	    }
	}

	final int stripRows = Math.max(1, Math.min(64,
		(int) (6_000_000L / Math.max(1L, (long) nc * Math.max(1, uniqueCount + numg + numOutputs)))));
	final int slots = 2;
	final float[][][] stripVals = new float[slots][uniqueCount][stripRows * nc];
	final boolean[][][] stripValid = new boolean[slots][uniqueCount][stripRows * nc];
	final boolean[][] combinedValid = new boolean[slots][stripRows * nc];
	final float[][][][] modelInputs = new float[slots][numg][][];
	for (int s = 0; s < slots; s++) {
	    for (int m = 0; m < numg; m++) {
		modelInputs[s][m] = new float[modelVarUnique[m].length][];
		for (int v = 0; v < modelVarUnique[m].length; v++) {
		    modelInputs[s][m][v] = stripVals[s][modelVarUnique[m][v]];
		}
	    }
	}
	final float[][][] modelPreds = new float[slots][numg][stripRows * nc];
	final boolean[][][] modelOutValid = new boolean[slots][numg][stripRows * nc];
	final float[][][] outValues = new float[slots][numOutputs][stripRows * nc];
	final boolean[][] outValid = new boolean[slots][stripRows * nc];

	final GridWriter[] writers = new GridWriter[numOutputs];
	final boolean[] parallelEnc = new boolean[numOutputs];
	ExecutorService pool = Executors.newFixedThreadPool(useThreads);
	ExecutorService writerPool = Executors.newFixedThreadPool(Math.min(numOutputs, useThreads));
	List<Future<Void>> pendingWrites = null;
	try {
	    for (int i = 0; i < numOutputs; i++) {
		writers[i] = new GridWriter(stubs[i], filenames[i], false);
		parallelEnc[i] = writers[i].prepareParallelEncode();
	    }
	    int stripIndex = 0;
	    for (int r0 = 0; r0 < nr; r0 += stripRows, stripIndex++) {
		if (Utils.interrupt) break;
		Utils.reportProgress((r0 * 100) / (double) nr);
		final int slot = stripIndex & 1;
		final int firstRow = r0;
		final int rows = Math.min(stripRows, nr - r0);
		List<Future<Void>> reads = new ArrayList<Future<Void>>(uniqueCount);
		for (int u = 0; u < uniqueCount; u++) {
		    final int idx = u;
		    reads.add(pool.submit(() -> {
			LazyGrid g = uniqueGrids.get(idx);
			float nodata = (float) g.getNODATA_value();
			float[] destV = stripVals[slot][idx];
			boolean[] destMask = stripValid[slot][idx];
			for (int dr = 0; dr < rows; dr++) {
			    float[] row = g.rowValues(firstRow + dr);
			    int base = dr * nc;
			    System.arraycopy(row, 0, destV, base, nc);
			    for (int c = 0; c < nc; c++) destMask[base + c] = (row[c] != nodata);
			}
			return null;
		    }));
		}
		awaitAll(reads);

		final int chunks = Math.min(useThreads, rows);
		final int finalOutputs = numOutputs;
		final GridWriter.EncodedChunk[][] encoded = new GridWriter.EncodedChunk[numOutputs][chunks];
		List<Future<Void>> evals = new ArrayList<Future<Void>>(chunks);
		for (int t = 0; t < chunks; t++) {
		    final int ti = t;
		    final int cRow0 = rows * ti / chunks;
		    final int cRows = rows * (ti + 1) / chunks - cRow0;
		    final int offset = cRow0 * nc;
		    final int cells = cRows * nc;
		    evals.add(pool.submit(() -> {
			System.arraycopy(stripValid[slot][0], offset, combinedValid[slot], offset, cells);
			for (int u = 1; u < uniqueCount; u++) {
			    boolean[] m = stripValid[slot][u];
			    for (int k = offset, end = offset + cells; k < end; k++) combinedValid[slot][k] &= m[k];
			}
			for (int m = 0; m < numg; m++) {
			    PredictionInput in = new PredictionInput(modelInputs[slot][m], combinedValid[slot], null,
				    firstRow + cRow0, 0L, cRows, nc, offset);
			    PredictionOutput out = new PredictionOutput(modelPreds[slot][m], null, modelOutValid[slot][m], offset);
			    kernels[m].evaluateBlock(in, out, kernels[m].newState());
			}
			double[] vals = new double[numg];
			int lowerIdx = (int) (numg * (1.0 - lowercifrac));
			for (int cell = offset, end = offset + cells; cell < end; cell++) {
			    boolean ok = combinedValid[slot][cell];
			    if (ok) {
				for (int m = 0; m < numg; m++) {
				    if (!modelOutValid[slot][m][cell]) { ok = false; break; }
				    vals[m] = modelPreds[slot][m][cell];
				}
			    }
			    outValid[slot][cell] = ok;
			    if (!ok) continue;
			    outValues[slot][0][cell] = (float) mean(vals);
			    if (finalOutputs > 1) {
				outValues[slot][1][cell] = (float) stddev(vals);
				outValues[slot][2][cell] = (float) min(vals);
				outValues[slot][3][cell] = (float) max(vals);
				Arrays.sort(vals);
				outValues[slot][4][cell] = (float) vals[numg / 2];
				if (finalOutputs > 5) outValues[slot][5][cell] = (float) vals[lowerIdx];
			    }
			}
			for (int w = 0; w < finalOutputs; w++) {
			    if (parallelEnc[w]) {
				encoded[w][ti] = writers[w].encodeChunkFloat(outValues[slot][w], outValid[slot], offset, cRows, nc);
			    }
			}
			return null;
		    }));
		}
		awaitAll(evals);

		if (pendingWrites != null) {
		    awaitAll(pendingWrites);
		    pendingWrites = null;
		}
		List<Future<Void>> writeTasks = new ArrayList<Future<Void>>(numOutputs);
		for (int w = 0; w < numOutputs; w++) {
		    final int wi = w;
		    writeTasks.add(writerPool.submit(() -> {
			if (parallelEnc[wi]) {
			    for (int t = 0; t < chunks; t++) writers[wi].writeEncodedChunk(encoded[wi][t]);
			} else {
			    writers[wi].writeStripFloat(outValues[slot][wi], outValid[slot], rows, nc);
			}
			return null;
		    }));
		}
		pendingWrites = writeTasks;
	    }
	    if (pendingWrites != null) {
		awaitAll(pendingWrites);
		pendingWrites = null;
	    }
	} finally {
	    pool.shutdownNow();
	    stopAndAwait(writerPool);
	    for (GridWriter writer : writers) {
		if (writer != null) {
		    try { writer.close(); } catch (IOException ignored) { }
		}
	    }
	}
    }

    private static void stopAndAwait(ExecutorService pool) {
	if (pool == null) return;
	pool.shutdown();
	boolean interrupted = Thread.interrupted();
	try {
	    while (!pool.isTerminated()) {
		try { pool.awaitTermination(1, TimeUnit.SECONDS); }
		catch (InterruptedException e) { interrupted = true; }
	    }
	} finally {
	    if (interrupted) Thread.currentThread().interrupt();
	}
    }

    private static void awaitAll(List<Future<Void>> futures) throws IOException {
	for (Future<Void> f : futures) {
	    try { f.get(); }
	    catch (ExecutionException failure) {
		Throwable cause = failure.getCause();
		if (cause instanceof IOException) throw (IOException) cause;
		if (cause instanceof RuntimeException) throw (RuntimeException) cause;
		if (cause instanceof Error) throw (Error) cause;
		throw new IOException(cause);
	    } catch (InterruptedException interrupted) {
		Thread.currentThread().interrupt();
		throw new IOException("Interrupted during parallel replicate summary", interrupted);
	    }
	}
    }

    public void go(String[] gridFiles, String outPrefix) throws IOException {
	int numg = gridFiles.length;
	LazyGrid[] grids = new LazyGrid[numg];
	for (int i=0; i<numg; i++)
	    grids[i] = new LazyGrid(gridFiles[i]);
	process(grids, outPrefix, ".");
    }
    
    
    boolean hasData;
    abstract class Mygrid extends Grid {
	public Mygrid(GridDimension dim, String name) { super(dim, name); }
	public abstract double eval();
	public boolean hasData(int r, int c) { return hasData; }
	public float eval(int r, int c) { return (float) eval(); }
    }

    double[] vals;
    Grid[] theGrids;
    void makevals(int r, int c) {
	hasData = true;
	for (int i=0; i<vals.length; i++) {
	    if (!theGrids[i].hasData(r,c)) {
		hasData = false;
		break;
	    }
	    vals[i] = theGrids[i].eval(r,c);
	}
    }
    
    void process(Grid[] grids, String outPrefix, String outDir) throws IOException {
	Utils.reportDoing("Creating average grid, stddev grid etc.");
	int numg = grids.length;
	dim = grids[0].getDimension();
	int nr = dim.getnrows(), nc = dim.getncols();
	vals = new double[numg];
	outPrefix = new File(outDir, outPrefix).getPath();
	theGrids = grids;

	Grid avg = new Grid(dim, species+" avg") { 
		public boolean hasData(int r, int c) {
		    makevals(r,c);
		    return hasData;
		}
		public float eval(int r, int c) { return (float) mean(vals); } };
	Grid stddev = new Mygrid(dim, species+" stddev") { 
		public double eval() { return stddev(vals); } };
	Grid min = new Mygrid(dim, species+" min") { 
		public double eval() { return min(vals); } };
	Grid max = new Mygrid(dim, species+" max") { 
		public double eval() { return max(vals); } };
	Grid median = new Mygrid(dim, species+" median") { 
		public double eval() { return median(vals); } };
	Grid lowerci = new Mygrid(dim, species+" lowerci") { 
		public double eval() { return lowerci(vals); } };

	Grid[] outgrids = new Grid[] { avg, stddev, min, max, median, lowerci };
	if (averagesOnly) outgrids = new Grid[] { avg };

	wroteLowerci=true;
	if (numg < 1/(1.0-lowercifrac)) {
	    outgrids = new Grid[] { avg, stddev, min, max, median };
	    wroteLowerci=false;
	}
	String[] names = new String[] { "avg", "stddev", "min", "max", "median", "lowerci" };
	String[] filenames = new String[outgrids.length];
	for (int i=0; i<filenames.length; i++)
	    filenames[i] = outPrefix+"_"+names[i]+suffix;
	GridWriter.writeGrids(outgrids, filenames, false);
    }

    public static double mean(double[] x) {
	double sum=0.0;
	for (int i=0; i<x.length; i++) sum += x[i];
	return sum/x.length;
    }
    public static double min(double[] x) {
	double min=x[0];
	for (int i=1; i<x.length; i++)
	    if (x[i] < min) min = x[i];
	return min;
    }
    public static double max(double[] x) {
	double max=x[0];
	for (int i=1; i<x.length; i++)
	    if (x[i] > max) max = x[i];
	return max;
    }
    // note: changes ordering of x
    public static double median(double[] x) {
	Arrays.sort(x);
	return x[x.length/2];
    }
    // note: changes ordering of x
    double lowerci(double[] x) {
	Arrays.sort(x);
	return x[(int) (x.length * (1.0-lowercifrac))];
    }
    public static double variance(double[] x) {
	double sum=0.0, mean=mean(x);
	for (int i=0; i<x.length; i++) sum += x[i]*x[i];
	double var=sum/x.length - mean*mean;
	return (var < 0.0 ? 0 : var);
    }
    public static double stddev(double[] x) { 
	return Math.sqrt(variance(x));
    }
    public static double stderr(double[] x) { 
	double vv = variance(x) * (x.length / (x.length-1));
	return Math.sqrt(vv);
    }
}
