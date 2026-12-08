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

public class Project {
    HashMap gridMap = new HashMap(), clampedGridMap = new HashMap();
    double linearPredictorNormalizer, densityNormalizer;
    int numPointsForNormalizer;
    String gridDir;
    GridSetFromFile gs = null;
    boolean doClamp;
    Grid priorDistribution=null;
    Layer[] needLayers; // used if projecting to a .csv
    double entropy = -1.0;
    Params params;
    double[][] raw2cum=null;
    ArrayList<Pfeature> allFeatures;
    private IdentityHashMap<Grid, VariableValue> variableValues;
    private ArrayList<VariableValue> orderedVariables;
    boolean bufferFeatures;
    int parallelThreads = 0;

    public Project(Params params) { 
	this.params = params;
	doClamp = is("doClamp");
    }

    boolean is(String s) { return params.getboolean(s); }
    boolean cumulative() { return params.cumulative(); }

    Grid[] allGrids() {
	ArrayList result = new ArrayList();
	for (Iterator it = gridMap.keySet().iterator(); it.hasNext(); )
	    result.add(gridMap.get(it.next()));
	return (Grid[]) result.toArray(new Grid[0]);
    }

    boolean inputsHaveData(Grid[] grids, int row, int column) {
	for (Grid grid : grids) if (!grid.hasData(row, column)) return false;
	return true;
    }

    ClampedGrid[] allClampedGrids() {
	return (ClampedGrid[]) clampedGridMap.values().toArray(new ClampedGrid[0]);
    }

    Grid getGrid(String s) throws IOException {
	if (!gridMap.containsKey(s))
	    gridMap.put(s, newGrid(s));
	return (Grid) gridMap.get(s);
    }

    Grid getClampedGrid(String s) throws IOException {
	if (!clampedGridMap.containsKey(s))
	    return getGrid(s);
	return (Grid) clampedGridMap.get(s);
    }

    Grid revGrid(final Grid g) {
	return new ReversedGrid(g);
    }

    public boolean mapping=false, exponent=false;
    public HashMap varmap;
    Grid mapGrid(final String filename) {
	return new Grid(new GridDimension(0,0,1,0,0), filename) {
		public float eval(int r, int c) { 
		    return (float) ((Double) varmap.get(filename)).doubleValue();
		}
		public boolean hasData(int r, int c) { return true; }
	    };
    }

    Grid newGrid(String filename) throws IOException {
	if (mapping) return mapGrid(filename);
	if (gs!=null) return gs.getGrid(filename);
	String path = Utils.getGridAbsolutePath(gridDir, filename);
	if (path==null) Utils.interrupt = true;
	if (Utils.interrupt) return null;
	String cfilename = Extractor.CachedGridFilename(path, true);
	return new LazyGrid(cfilename);
    }

    public void doProject(String lambdaFile, String gridDir, String outFile) throws IOException {
	doProject(lambdaFile, gridDir, outFile, null);
    }
    public void doProject(String lambdaFile, GridSetFromFile gs, String outFile) throws IOException {
	this.gs = gs;
	doProject(lambdaFile, (String) null, outFile, null);
    }
    public void doProject(String lambdaFile, String gridDir, String outFile, String clampedFileName) throws IOException {
	Utils.reportDoing("Projecting...");
	int useThreads = parallelThreads > 0 ? parallelThreads
		: (Utils.isWorkerProgressSuppressed() ? 1 : (params == null ? 1 : Math.max(1, params.getint("threads"))));
	if (useThreads > 1 && gridDir != null && !new File(gridDir).isFile() && !mapping) {
	    bufferFeatures = true;
	}
	// Keep public factory dispatch for subclasses that supply their own grids.
	Grid[] outGrids = projectGrid(lambdaFile, gridDir);
	ProjectionConfig config = null;
	ProjectedGrid frozenParallel = null;
	if (outGrids!=null && outGrids.length>0 && outGrids[0] instanceof ProjectedGrid) {
	    ProjectedGrid original = (ProjectedGrid) outGrids[0];
	    boolean ownPair = outGrids.length==2 && outGrids[1] instanceof ClampingGrid &&
		((ClampingGrid) outGrids[1]).prediction==original;
	    if (original.owner()==this && (clampedFileName==null || ownPair)) {
		Grid clampMetadata = ownPair ? outGrids[1] : null;
		ProjectedGrid frozen = new ProjectedGrid(original, clampedFileName!=null);
		frozenParallel = frozen;
		outGrids = projectionGrids(frozen, clampedFileName!=null);
		if (clampedFileName!=null) {
		    outGrids[1].name = clampMetadata.getName();
		    outGrids[1].NODATA_value = clampMetadata.NODATA_value;
		    outGrids[1].setDimension(clampMetadata.getDimension());
		}
		config = frozen.config;
	    }
	}
	if (clampedFileName==null) outGrids = new Grid[] { outGrids[0] };
	if (!Utils.interrupt) {
	    String outputName = config==null ? params.getString("outputformat") : config.outputName;
	    outGrids[0].name = outGrids[0].name + " " + outputName + " values";
	    String[] filenames = new String[] { outFile, clampedFileName };
	    boolean notScientific = config==null ? cumulative() : config.format==CUMULATIVE;
	    if (useThreads > 1 && frozenParallel != null && canRunParallelStrip(frozenParallel)) {
		writeProjectedParallel(frozenParallel, outGrids, filenames, notScientific, useThreads);
	    } else {
		GridWriter.writeGrids(outGrids, filenames, notScientific);
	    }
	}
	close();
    }

    private static boolean canRunParallelStrip(ProjectedGrid frozen) {
	if (frozen.buffered == null || frozen.getDimension().getnrows() <= 1) return false;
	for (Grid g : frozen.grids) if (!(g instanceof LazyGrid)) return false;
	Grid prior = frozen.prior();
	return prior == null || prior instanceof LazyGrid;
    }

    private void writeProjectedParallel(final ProjectedGrid frozen, Grid[] outGrids, String[] filenames,
	    boolean notScientific, int useThreads) throws IOException {
	final GridDimension dim = frozen.getDimension();
	final int nr = dim.getnrows(), nc = dim.getncols();
	final List<LazyGrid> uniqueGrids = new ArrayList<LazyGrid>();
	final IdentityHashMap<Grid, Integer> gridIndices = new IdentityHashMap<Grid, Integer>();
	for (VariableValue vv : frozen.variables) {
	    if (!gridIndices.containsKey(vv.grid)) {
		gridIndices.put(vv.grid, uniqueGrids.size());
		uniqueGrids.add((LazyGrid) vv.grid);
	    }
	}
	final Grid priorGrid = frozen.prior();
	final int priorIdx;
	if (priorGrid != null) {
	    Integer existing = gridIndices.get(priorGrid);
	    if (existing != null) priorIdx = existing.intValue();
	    else {
		priorIdx = uniqueGrids.size();
		gridIndices.put(priorGrid, priorIdx);
		uniqueGrids.add((LazyGrid) priorGrid);
	    }
	} else priorIdx = -1;

	final int uniqueCount = uniqueGrids.size();
	final int varCount = frozen.variables.length;
	final int[] varToUnique = new int[varCount];
	for (int v = 0; v < varCount; v++) varToUnique[v] = gridIndices.get(frozen.variables[v].grid).intValue();

	final int numOutputs = outGrids.length;
	final GridWriter[] writers = new GridWriter[numOutputs];
	final boolean[] parallelEnc = new boolean[numOutputs];
	final int stripRows = Math.max(1, Math.min(64,
		(int) (6_000_000L / Math.max(1L, (long) nc * Math.max(1, uniqueCount + numOutputs + 1)))));
	final int slots = 2;
	final float[][][] stripVals = new float[slots][uniqueCount][stripRows * nc];
	final boolean[][][] stripValid = new boolean[slots][uniqueCount][stripRows * nc];
	final float[][][] varArrays = new float[slots][varCount][];
	for (int s = 0; s < slots; s++) {
	    for (int v = 0; v < varCount; v++) varArrays[s][v] = stripVals[s][varToUnique[v]];
	}
	final boolean[][] combinedValid = new boolean[slots][stripRows * nc];
	final float[][] predictions = new float[slots][stripRows * nc];
	final float[][] clamping = numOutputs > 1 ? new float[slots][stripRows * nc] : null;
	final boolean[][] outValid = new boolean[slots][stripRows * nc];

	ExecutorService pool = Executors.newFixedThreadPool(useThreads);
	ExecutorService writerPool = Executors.newFixedThreadPool(numOutputs);
	List<Future<Void>> pendingWrites = null;
	try {
	    for (int i = 0; i < numOutputs; i++) {
		writers[i] = new GridWriter(outGrids[i], filenames[i], notScientific);
		parallelEnc[i] = writers[i].prepareParallelEncode();
	    }
	    int stripIndex = 0;
	    for (int r0 = 0; r0 < nr; r0 += stripRows, stripIndex++) {
		if (Utils.interrupt) break;
		Utils.reportProgress((r0 * 100) / (double) nr);
		final int slot = stripIndex & 1;
		final int firstRow = r0;
		final int rows = Math.min(stripRows, nr - r0);
		if (uniqueCount > 0) {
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
		}
		final int chunks = Math.min(useThreads, rows);
		final float[] priorArr = priorIdx >= 0 ? stripVals[slot][priorIdx] : null;
		final GridWriter.EncodedChunk[][] encoded = new GridWriter.EncodedChunk[numOutputs][chunks];
		List<Future<Void>> evals = new ArrayList<Future<Void>>(chunks);
		for (int t = 0; t < chunks; t++) {
		    final int ti = t;
		    final int cRow0 = rows * ti / chunks;
		    final int cRows = rows * (ti + 1) / chunks - cRow0;
		    final int offset = cRow0 * nc;
		    final int cells = cRows * nc;
		    evals.add(pool.submit(() -> {
			if (uniqueCount == 0) {
			    Arrays.fill(combinedValid[slot], offset, offset + cells, true);
			} else {
			    System.arraycopy(stripValid[slot][0], offset, combinedValid[slot], offset, cells);
			    for (int u = 1; u < uniqueCount; u++) {
				boolean[] m = stripValid[slot][u];
				for (int k = offset, end = offset + cells; k < end; k++) combinedValid[slot][k] &= m[k];
			    }
			}
			PredictionInput input = new PredictionInput(varArrays[slot], combinedValid[slot], priorArr,
				firstRow + cRow0, 0L, cRows, nc, offset);
			PredictionOutput output = new PredictionOutput(predictions[slot],
				clamping == null ? null : clamping[slot], outValid[slot], offset);
			frozen.evaluateBlock(input, output, new PredictionState());
			for (int o = 0; o < numOutputs; o++) {
			    if (parallelEnc[o]) {
				float[] src = (o == 0) ? predictions[slot] : clamping[slot];
				encoded[o][ti] = writers[o].encodeChunkFloat(src, outValid[slot], offset, cRows, nc);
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
		List<Future<Void>> nextWrites = new ArrayList<Future<Void>>(numOutputs);
		for (int o = 0; o < numOutputs; o++) {
		    final int oi = o;
		    nextWrites.add(writerPool.submit(() -> {
			if (parallelEnc[oi]) {
			    for (int t = 0; t < chunks; t++) writers[oi].writeEncodedChunk(encoded[oi][t]);
			} else {
			    float[] src = (oi == 0) ? predictions[slot] : clamping[slot];
			    writers[oi].writeStripFloat(src, outValid[slot], rows, nc);
			}
			return null;
		    }));
		}
		pendingWrites = nextWrites;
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

    /** Projects multiple independent models in one shared-read, double-buffered parallel pass. */
    static boolean projectBatchParallel(Params params, String gridDir, String[] lambdaFiles,
	    double[] entropies, String[] outFiles, int useThreads) throws IOException {
	if (useThreads <= 1 || lambdaFiles == null || lambdaFiles.length < 2
		|| gridDir == null || new File(gridDir).isFile()) {
	    return false;
	}
	final int batch = lambdaFiles.length;
	final Map<String, Grid> sharedGrids = new HashMap<String, Grid>();
	final Project[] projects = new Project[batch];
	final ProjectedGrid[] frozen = new ProjectedGrid[batch];
	final Grid[] outGrids = new Grid[batch];
	final boolean[] notScientific = new boolean[batch];
	try {
	    for (int m = 0; m < batch; m++) {
		if (Utils.interrupt) return false;
		projects[m] = new Project(params) {
		    @Override Grid newGrid(String filename) throws IOException {
			Grid cached = sharedGrids.get(filename);
			if (cached != null) return cached;
			Grid created = super.newGrid(filename);
			if (created != null) sharedGrids.put(filename, created);
			return created;
		    }
		};
		projects[m].entropy = entropies[m];
		projects[m].bufferFeatures = true;
		Grid[] out = projects[m].projectGridForFile(lambdaFiles[m], gridDir, false);
		if (out == null || out.length == 0 || !(out[0] instanceof ProjectedGrid)) return false;
		ProjectedGrid original = (ProjectedGrid) out[0];
		if (original.owner() != projects[m]) return false;
		ProjectedGrid f = projects[m].new ProjectedGrid(original, false);
		if (!canRunParallelStrip(f) || f.prior() != null) return false;
		if (m > 0) {
		    GridDimension d0 = frozen[0].getDimension();
		    GridDimension dm = f.getDimension();
		    if (dm.getnrows() != d0.getnrows() || dm.getncols() != d0.getncols()) return false;
		}
		Grid[] wrapped = projects[m].projectionGrids(f, false);
		String outputName = f.config == null ? params.getString("outputformat") : f.config.outputName;
		wrapped[0].name = wrapped[0].name + " " + outputName + " values";
		outGrids[m] = wrapped[0];
		notScientific[m] = f.config == null ? projects[m].cumulative() : f.config.format == CUMULATIVE;
		frozen[m] = f;
	    }

	    final GridDimension dim = frozen[0].getDimension();
	    final int nr = dim.getnrows(), nc = dim.getncols();
	    final List<LazyGrid> uniqueGrids = new ArrayList<LazyGrid>();
	    final IdentityHashMap<Grid, Integer> gridIndices = new IdentityHashMap<Grid, Integer>();
	    final int[][] modelVarToUnique = new int[batch][];
	    final int[][] modelUniqueIndices = new int[batch][];
	    for (int m = 0; m < batch; m++) {
		VariableValue[] vars = frozen[m].variables;
		modelVarToUnique[m] = new int[vars.length];
		LinkedHashSet<Integer> seenUnique = new LinkedHashSet<Integer>();
		for (int v = 0; v < vars.length; v++) {
		    Grid g = vars[v].grid;
		    Integer idx = gridIndices.get(g);
		    if (idx == null) {
			idx = Integer.valueOf(uniqueGrids.size());
			gridIndices.put(g, idx);
			uniqueGrids.add((LazyGrid) g);
		    }
		    modelVarToUnique[m][v] = idx.intValue();
		    seenUnique.add(idx);
		}
		modelUniqueIndices[m] = new int[seenUnique.size()];
		int k = 0;
		for (Integer idx : seenUnique) modelUniqueIndices[m][k++] = idx.intValue();
	    }

	    final int uniqueCount = uniqueGrids.size();
	    final int stripRows = Math.max(1, Math.min(64,
		    (int) (6_000_000L / Math.max(1L, (long) nc * Math.max(1, uniqueCount + batch)))));
	    final int slots = 2;
	    final float[][][] stripVals = new float[slots][uniqueCount][stripRows * nc];
	    final boolean[][][] stripValid = new boolean[slots][uniqueCount][stripRows * nc];
	    final float[][][][] modelVarArrays = new float[slots][batch][][];
	    for (int s = 0; s < slots; s++) {
		for (int m = 0; m < batch; m++) {
		    modelVarArrays[s][m] = new float[modelVarToUnique[m].length][];
		    for (int v = 0; v < modelVarToUnique[m].length; v++) {
			modelVarArrays[s][m][v] = stripVals[s][modelVarToUnique[m][v]];
		    }
		}
	    }
	    final boolean[][][] modelCombinedValid = new boolean[slots][batch][stripRows * nc];
	    final float[][][] modelPreds = new float[slots][batch][stripRows * nc];
	    final boolean[][][] modelOutValid = new boolean[slots][batch][stripRows * nc];

	    final GridWriter[] writers = new GridWriter[batch];
	    final boolean[] parallelEnc = new boolean[batch];
	    ExecutorService pool = Executors.newFixedThreadPool(useThreads);
	    ExecutorService writerPool = Executors.newFixedThreadPool(Math.min(batch, useThreads));
	    List<Future<Void>> pendingWrites = null;
	    Utils.reportDoing("Projecting batch (" + batch + " models)...");
	    try {
		for (int m = 0; m < batch; m++) {
		    writers[m] = new GridWriter(outGrids[m], outFiles[m], notScientific[m]);
		    parallelEnc[m] = writers[m].prepareParallelEncode();
		}
		int stripIndex = 0;
		for (int r0 = 0; r0 < nr; r0 += stripRows, stripIndex++) {
		    if (Utils.interrupt) break;
		    Utils.reportProgress((r0 * 100) / (double) nr);
		    final int slot = stripIndex & 1;
		    final int firstRow = r0;
		    final int rows = Math.min(stripRows, nr - r0);
		    if (uniqueCount > 0) {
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
		    }

		    final int rowChunks = Math.max(1, Math.min(rows, (useThreads + batch - 1) / batch));
		    final GridWriter.EncodedChunk[][] encoded = new GridWriter.EncodedChunk[batch][rowChunks];
		    List<Future<Void>> evals = new ArrayList<Future<Void>>(batch * rowChunks);
		    for (int m = 0; m < batch; m++) {
			final int mi = m;
			final int[] mUnique = modelUniqueIndices[mi];
			for (int t = 0; t < rowChunks; t++) {
			    final int ti = t;
			    final int cRow0 = rows * ti / rowChunks;
			    final int cRows = rows * (ti + 1) / rowChunks - cRow0;
			    final int offset = cRow0 * nc;
			    final int cells = cRows * nc;
			    evals.add(pool.submit(() -> {
				if (mUnique.length == 0) {
				    Arrays.fill(modelCombinedValid[slot][mi], offset, offset + cells, true);
				} else {
				    System.arraycopy(stripValid[slot][mUnique[0]], offset, modelCombinedValid[slot][mi], offset, cells);
				    for (int u = 1; u < mUnique.length; u++) {
					boolean[] mask = stripValid[slot][mUnique[u]];
					for (int k = offset, end = offset + cells; k < end; k++) {
					    modelCombinedValid[slot][mi][k] &= mask[k];
					}
				    }
				}
				PredictionInput in = new PredictionInput(modelVarArrays[slot][mi], modelCombinedValid[slot][mi], null,
					firstRow + cRow0, 0L, cRows, nc, offset);
				PredictionOutput out = new PredictionOutput(modelPreds[slot][mi], null, modelOutValid[slot][mi], offset);
				frozen[mi].evaluateBlock(in, out, new PredictionState());
				if (parallelEnc[mi]) {
				    encoded[mi][ti] = writers[mi].encodeChunkFloat(modelPreds[slot][mi], modelOutValid[slot][mi], offset, cRows, nc);
				}
				return null;
			    }));
			}
		    }
		    awaitAll(evals);

		    if (pendingWrites != null) {
			awaitAll(pendingWrites);
			pendingWrites = null;
		    }
		    List<Future<Void>> nextWrites = new ArrayList<Future<Void>>(batch);
		    for (int m = 0; m < batch; m++) {
			final int mi = m;
			nextWrites.add(writerPool.submit(() -> {
			    if (parallelEnc[mi]) {
				for (int t = 0; t < rowChunks; t++) writers[mi].writeEncodedChunk(encoded[mi][t]);
			    } else {
				writers[mi].writeStripFloat(modelPreds[slot][mi], modelOutValid[slot][mi], rows, nc);
			    }
			    return null;
			}));
		    }
		    pendingWrites = nextWrites;
		}
		if (pendingWrites != null) {
		    awaitAll(pendingWrites);
		    pendingWrites = null;
		}
		return true;
	    } finally {
		pool.shutdownNow();
		stopAndAwait(writerPool);
		for (GridWriter writer : writers) {
		    if (writer != null) {
			try { writer.close(); } catch (IOException ignored) { }
		    }
		}
	    }
	} finally {
	    for (Grid g : sharedGrids.values()) {
		if (g instanceof LazyGrid) {
		    try { ((LazyGrid) g).close(); } catch (IOException ignored) { }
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
		throw new IOException("Interrupted during parallel projection", interrupted);
	    }
	}
    }

    public HashSet gridNames() {
	HashSet result = new HashSet();
	for (Grid g: allGrids()) {
	    result.add(g.getName());
	}
	return result;
    }

    void close() throws IOException {
	Grid[] grids = allGrids();
	for (int i=0; i<grids.length; i++)
	    if (grids[i] instanceof LazyGrid)
		((LazyGrid) grids[i]).close();
    }

    public Grid[] projectGrid(final String lambdaFile, String gridDir) throws IOException {
	return projectGrid(lambdaFile, gridDir, false, true);
    }

    // Evaluate retains live Params, but never requests the second output grid.
    Grid projectPredictionGrid(String lambdaFile, String gridDir) throws IOException {
	return projectGrid(lambdaFile, gridDir, false, false)[0];
    }

    // Only file projection freezes options; public projectGrid remains dynamic.
    Grid[] projectGridForFile(String lambdaFile, String gridDir, boolean clampOutput) throws IOException {
	return projectGrid(lambdaFile, gridDir, true, clampOutput);
    }

    private Grid[] projectGrid(final String lambdaFile, String gridDir,
			      boolean frozen, boolean clampOutput) throws IOException {
	if (gridDir!=null && new File(gridDir).isFile())
	    gs = new GridSetFromFile(gridDir, needLayers);
	this.gridDir = gridDir;
	BufferedReader in = new BufferedReader(new File(lambdaFile).exists() ?
					       new FileReader(lambdaFile):
					       new StringReader(lambdaFile));
	String gridname = new File(lambdaFile).getName().replaceAll(".lambdas", "");
	allFeatures = new ArrayList();
	variableValues = new IdentityHashMap<Grid, VariableValue>();
	orderedVariables = new ArrayList<VariableValue>();
	ArrayList allLambdas = new ArrayList();
	String line;
	while ((line=in.readLine()) != null) {
	    StringTokenizer st = new StringTokenizer(line, ",");
	    String descr = st.nextToken();
	    double lambda = Double.parseDouble(st.nextToken());
	    double min=0.0, max=1.0;
	    if (st.hasMoreTokens()) {
		min = Double.parseDouble(st.nextToken());
		max = Double.parseDouble(st.nextToken());
	    }
	    Pfeature g=null;
	    int index;
	    if ((index = descr.indexOf('*')) != -1) { // product
		String f0 = descr.substring(0,index);
		String f1 = descr.substring(index+1);
		g = new ProductGrid(getClampedGrid(f0), getClampedGrid(f1));
	    }
	    else if ((index = descr.indexOf("^2")) != -1) { // quadratic
		String f0 = descr.substring(0,index);
		g = new SquareGrid(getClampedGrid(f0));
	    }
	    else if ((index = descr.indexOf("^p")) != -1) { // polyhedral
		String f0 = descr.substring(0,index);
		g = new PolyhedralGrid(getClampedGrid(f0));
	    }
	    else if ((index = descr.indexOf('=')) != -1) { // binary
		String f0 = descr.substring(1,index);
		double val = Double.parseDouble(descr.substring(index+1, descr.length()-1));
		Grid gg = getGrid(f0);
		if (Utils.interrupt) return null;
		g = new BinaryGrid(gg, val);
	    }
	    else if ((index = descr.indexOf('<')) != -1) { // threshold
		String f0 = descr.substring(index+1, descr.length()-1);
		double val = Double.parseDouble(descr.substring(1,index));
		g = new ThresholdGrid(getGrid(f0), val);
	    }
	    else if ((index = descr.indexOf('\'')) != -1) { // hinge
		String f0 = descr.substring(index+1);
		//		g = new HingeGrid(getGrid(f0), min, max);
		allLambdas.add(new Double(lambda));
		HingeGrid gg = new HingeGrid(getGrid(f0), min, max);
		gg.name = descr;
		allFeatures.add(gg);
	    }
	    else if ((index = descr.indexOf('`')) != -1) { // revhinge
		String f0 = descr.substring(index+1);
		//		g = new HingeGrid(getGrid(f0), min, max);
		allLambdas.add(new Double(lambda));
		HingeGrid gg = new HingeGrid(revGrid(getGrid(f0)), -max, -min);
		gg.name = descr;
		allFeatures.add(gg);
	    }
	    else if (descr.equals("linearPredictorNormalizer"))
		linearPredictorNormalizer = lambda;
	    else if (descr.equals("densityNormalizer"))
		densityNormalizer = lambda;
	    else if (descr.equals("numBackgroundPoints"))
		numPointsForNormalizer = (int) lambda;
	    else if (descr.equals("entropy"))
		entropy = lambda;
	    else { // linear
		Grid gg = getGrid(descr);
		if (Utils.interrupt) return null;
		g = new LinearGrid(gg);
		clampedGridMap.put(descr, new ClampedGrid(gg, min, max));
	    }
	    if (g!=null) {
		Pfeature gg = new ScaledGrid(g, min, max);
		allLambdas.add(new Double(lambda));
		allFeatures.add(gg);
		gg.name = descr;
	    }
	}
	in.close();

	final Grid[] grids = allGrids();
	ArrayList<Pfeature> activeFeatures = new ArrayList<Pfeature>();
	ArrayList<Double> activeLambdas = new ArrayList<Double>();
	for (int i=0; i<allFeatures.size(); i++) {
	    double lambda = ((Double) allLambdas.get(i)).doubleValue();
	    if (lambda != 0.0) {
		activeFeatures.add(allFeatures.get(i));
		activeLambdas.add(Double.valueOf(lambda));
	    }
	}
	final Pfeature[] features = activeFeatures.toArray(new Pfeature[0]);
	final double[] lambdas = new double[features.length];
	for (int i=0; i<lambdas.length; i++) lambdas[i] = activeLambdas.get(i).doubleValue();

	GridDimension dim = grids[0].getDimension();
	for (int i=1; i<grids.length; i++) {
	    if (!grids[i].getDimension().equals(dim))
		throw new IOException("Files " + grids[0].getName() + " and " + grids[i].getName() + " in directory " + gridDir + " have different geographic dimensions");
	}

	final ClampedGrid[] cgrids = allClampedGrids();
	final GridValue[] clampValues = new GridValue[cgrids.length];
	for (int i=0; i<cgrids.length; i++) clampValues[i] = valueOf(cgrids[i].g);
	// Retain the complete source dependency set, independently of active features.
	for (int i=0; i<grids.length; i++) valueOf(grids[i]);
	if (cumulative() && raw2cum==null)
	    raw2cum = readCumulativeIndex(Runner.raw2cumfile(lambdaFile));
	final ProjectedGrid outGrid = new ProjectedGrid(dim, gridname, grids, cgrids, clampValues,
		features, lambdas, orderedVariables.toArray(new VariableValue[0]), frozen, clampOutput);
	return projectionGrids(outGrid, clampOutput);
    }

    private Grid[] projectionGrids(ProjectedGrid prediction, boolean clampOutput) {
	return clampOutput ? new Grid[] { prediction, new ClampingGrid(prediction) } : new Grid[] { prediction };
    }

    private final class ClampingGrid extends Grid {
	final ProjectedGrid prediction;
	ClampingGrid(ProjectedGrid prediction) {
	    super(prediction.getDimension(), "Clamping");
	    this.prediction=prediction;
	}
	public boolean hasData(int r, int c) { return prediction.state.hasData; }
	public float eval(int r, int c) {
	    return (float) Math.abs(prediction.state.clampedPrediction-prediction.state.unclampedPrediction);
	}
    }

    private static final int RAW=0, LOGISTIC=1, CLOGLOG=2, CUMULATIVE=3;
    private static int outputFormat(String name) {
	String lower = name.toLowerCase();
	if (lower.equals("logistic")) return LOGISTIC;
	if (lower.equals("cloglog")) return CLOGLOG;
	if (lower.equals("cumulative")) return CUMULATIVE;
	return RAW;
    }

    /** Options and repeated fixed expressions for a single file projection. */
    private final class ProjectionConfig {
	final String outputName = params.getString("outputformat");
	final int format = outputFormat(outputName);
	final boolean clamp = is("doClamp"), exponent = Project.this.exponent;
	final double entropy = Project.this.entropy, expEntropy = Math.exp(entropy);
	final double prevalence = params.getDefaultprevalence();
	final Grid prior = priorDistribution;
	final double[][] cumulativeIndex = raw2cum;
    }

    private final class ProjectedGrid extends Grid implements PredictionKernel {
	final PredictionState state = new PredictionState();
	final ProjectionConfig config;
	final boolean fade, minclamp, strictClamp, clampOutput;
	final Grid[] grids;
	final ClampedGrid[] cgrids;
	final GridValue[] clampValues;
	final Pfeature[] features;
	final double[] lambdas;
	final BufferFeature[] buffered;
	final CompiledBufferProgram compiled;
	final VariableValue[] variables;
	final double dN, lPN;

	ProjectedGrid(GridDimension dim, String name, Grid[] grids, ClampedGrid[] cgrids,
		      GridValue[] clampValues, Pfeature[] features, double[] lambdas,
		      VariableValue[] variables, boolean frozen, boolean clampOutput) {
	    super(dim, name);
	    this.grids=grids; this.cgrids=cgrids; this.clampValues=clampValues;
	    this.features=features; this.lambdas=lambdas; this.variables=variables;
	    buffered = bufferFeatures ? compileBufferFeatures(features) : null;
	    compiled = compileBufferProgram(buffered, lambdas);
	    fade=is("fadeByClamping"); minclamp=is("minClamping"); strictClamp=!is("extrapolate");
	    dN=densityNormalizer; lPN=linearPredictorNormalizer;
	    this.clampOutput=clampOutput;
	    config = frozen ? new ProjectionConfig() : null;
	}

	// Freeze only the known implementation, retaining all parsed arrays and
	// construction-captured flags while giving the file writer its own state pair.
	ProjectedGrid(ProjectedGrid source, boolean clampOutput) {
	    super(source.getDimension(), source.getName());
	    grids=source.grids; cgrids=source.cgrids; clampValues=source.clampValues;
	    features=source.features; lambdas=source.lambdas; variables=source.variables;
	    buffered=source.buffered;
	    compiled=source.compiled;
	    fade=source.fade; minclamp=source.minclamp; strictClamp=source.strictClamp;
	    dN=source.dN; lPN=source.lPN;
	    NODATA_value=source.NODATA_value;
	    this.clampOutput=clampOutput;
	    config = source.config==null ? new ProjectionConfig() : source.config;
	}

	Project owner() { return Project.this; }

	Grid prior() { return config==null ? priorDistribution : config.prior; }
	boolean exponent() { return config==null ? Project.this.exponent : config.exponent; }

	public boolean hasData(int r, int c) {
	    state.hasData=false;
	    if (!inputsHaveData(grids, r, c)) return false;
	    Grid prior = prior();
	    if (prior!=null && !prior.hasData(r,c)) return false;
	    state.hasData=true;
	    return true;
	}

	boolean wouldExtrapolate(int r, int c, PredictionState work) {
	    for (int i=0; i<cgrids.length; i++) {
		if (work.input==null) {
		    if (cgrids[i].wouldClamp(r,c)) return true;
		} else {
		    float value = clampValues[i].eval(r,c,false,work);
		    if (value<cgrids[i].min || value>cgrids[i].max) return true;
		}
	    }
	    return false;
	}

	double pred(int r, int c, boolean clamp, boolean complaints, PredictionState work) {
	    double sum=0.0;
	    // Filtering preserves lambda-file order and each original multiply/add.
	    if (compiled!=null && work.input!=null) {
		double[] slots = work.slotScratch;
		int needed = compiled.slotScratchLength();
		if (slots == null || slots.length < needed) {
		    slots = new double[needed];
		    work.slotScratch = slots;
		}
		sum = compiled.eval(work.input.variables, work.cell, clamp, slots);
	    } else if (buffered!=null && work.input!=null) {
		float[][] values = work.input.variables;
		int cell = work.cell;
		for (int i=0; i<buffered.length; i++) sum += lambdas[i] * buffered[i].eval(values,cell,clamp);
	    } else {
		for (int i=0; i<features.length; i++) sum += lambdas[i] * features[i].eval(r,c,clamp,work);
	    }
	    if (exponent()) return sum-lPN;
	    double pred = Math.exp(sum-lPN) / dN;
	    if (pred>1) pred=1;
	    Grid prior = prior();
	    if (prior!=null)
		pred *= work.input==null ? prior.eval(r,c) : work.input.priorValues[work.cell];
	    double ent = config==null ? entropy : config.entropy;
	    int format = config==null ? outputFormat(params.getString("outputformat")) : config.format;
	    if (ent!=-1 && format==LOGISTIC) {
		if (config==null) pred = logistic(pred, ent);
		else {
		    double v = pred * config.expEntropy;
		    double dp = config.prevalence;
		    pred = dp*v / ((1-dp)+dp*v);
		}
	    }
	    if (ent!=-1 && format==CLOGLOG)
		pred = config==null ? cloglog(pred, ent) : 1-Math.exp(-pred * config.expEntropy);
	    if (Double.isNaN(pred) || Double.isInfinite(pred) || Float.isInfinite((float) pred)) {
		double newPred = (sum>lPN) ? (format==CUMULATIVE?100:1.0) : 0.0;
		if (complaints) {
		    PredictionInput block = work.input;
		    int index = block == null ? 0 : work.cell - block.offset;
		    long row = block == null ? r : block.firstRow + index / block.columns;
		    long column = block == null ? c : block.firstColumn + index % block.columns;
		    Utils.warn("Setting prediction at row " + row + " column " + column + " to " + newPred + ", was " + pred + "; sum=" + sum + " lPN " + lPN + " pred=" + pred + " dN=" + dN + " entropy=" + ent);
		}
		pred = newPred;
	    }
	    if (format==CUMULATIVE)
		return interpolateCumulative(config==null ? raw2cum : config.cumulativeIndex, pred);
	    return pred;
	}

	float evaluateCell(int r, int c, PredictionState work, boolean needClampOutput) {
	    boolean clamp = config==null ? is("doClamp") : config.clamp;
	    double pred = work.clampedPrediction = pred(r,c,clamp,true,work);
	    work.unclampedPrediction = clamp && (needClampOutput || minclamp || fade)
		? pred(r,c,false,false,work) : pred;
	    if (work.unclampedPrediction < pred && minclamp) pred = work.unclampedPrediction;
	    if (strictClamp && wouldExtrapolate(r,c,work)) pred = exponent() ? -100.0 : 0.0;
	    if (fade) {
		pred -= Math.abs(work.clampedPrediction-work.unclampedPrediction);
		if (pred<0 && !exponent()) pred=0;
	    }
	    return (float) pred;
	}

	public float eval(int r, int c) {
	    // Keep the package-level feature inspection API's last clamp setting.
	    // Prediction itself uses the explicit argument and independent state.
	    doClamp = config==null ? is("doClamp") : config.clamp;
	    return evaluateCell(r,c,state,clampOutput);
	}
	public PredictionState newState() { return new PredictionState(); }
	public String[] variableNames() {
	    String[] names = new String[variables.length];
	    for (int i=0; i<names.length; i++) names[i] = variables[i].grid.getName();
	    return names;
	}
	public boolean[] numericVariables() {
	    boolean[] required = new boolean[variables.length];
	    for (Pfeature feature : features) feature.markVariables(required);
	    if (strictClamp) for (GridValue value : clampValues) required[value.variableIndex()] = true;
	    return required;
	}
	public void evaluateBlock(PredictionInput input, PredictionOutput output, PredictionState work) {
	    if (input==null || output==null || work==null) throw new IllegalArgumentException("Missing prediction block argument");
	    if (input.variables.length!=variables.length) throw new IllegalArgumentException("Incorrect number of prediction variables");
	    if (prior()!=null && input.priorValues==null) throw new IllegalArgumentException("Missing prior distribution buffer");
	    output.checkLength(input.length);
	    if (work.input!=null) throw new IllegalArgumentException("Prediction state is already in use");
	    work.input = input;
	    try {
		for (int i=0; i<input.length; i++) {
		    work.cell=input.offset+i;
		    int target = output.offset+i;
		    output.hasData[target] = work.hasData = input.hasData[work.cell];
		    if (!work.hasData) {
			output.predictions[target] = getNODATA_value();
			if (output.clamping!=null) output.clamping[target] = getNODATA_value();
			continue;
		    }
		    // Buffered features address inputs through work.cell. Coordinates are needed only for diagnostics.
		    output.predictions[target] = evaluateCell(0,0,work,output.clamping!=null);
		    if (output.clamping!=null)
			output.clamping[target] = (float) Math.abs(work.clampedPrediction-work.unclampedPrediction);
		}
	    } finally { work.input=null; }
	}
    }
	    
    double logistic(double raw, double entropy) {
	return logistic(raw, entropy, params.getDefaultprevalence());
    }
    static double logistic(double raw, double entropy, double dp) {
	double v = raw * Math.exp(entropy);
	return dp*v / ((1-dp)+dp*v);
    }
    static double cloglog(double raw, double entropy) {
	return 1-Math.exp(-raw * Math.exp(entropy));
    }
    double occurrenceProbability(double raw, double entropy) {
        return params.logistic() ? logistic(raw, entropy) : cloglog(raw, entropy);
    }

    /*
    static Grid toCumulativeCareful(final Grid grid, final String raw2cumfile, boolean tryit) throws IOException {
	Utils.reportDoing("Making cumulative projection");
	GridDimension dim = grid.getDimension();
	//	long spaceNeeded = 9 * dim.getnrows() * (long) dim.getncols();  // 1 boolean, 1 float, 1 int
	//	boolean hasSpace = Utils.testMemory(spaceNeeded);
	Utils.reportMemory("toCumulativeCareful");
	//	if (!tryit || (raw2cumfile!=null && !hasSpace)) {  
	// approximate the cumulative transform
	    Utils.echoln("Interpolating from " + raw2cumfile);
	    return new Grid(dim, grid.getName()) {
		    double[][] raw2cum;
		    { raw2cum = readCumulativeIndex(raw2cumfile); }
		    public boolean hasData(int r, int c) { return grid.hasData(r,c); }
		    public float eval(int r, int c) { 
			double val = grid.eval(r,c);
			return (float) interpolateCumulative(raw2cum, val);
		    }
		};
	    //	}
	    //	else
	    //	    return toCumulative(grid);
    }
    */
    // Assumes returned grid will be accessed exactly once, from top left
    /*  There's a bug here somewhere, causes striping of results 
        (perhaps an issue with nodatas?)

    static Grid toCumulative(Grid grid) {
	int nrows = grid.getDimension().getnrows();
	int ncols = grid.getDimension().getncols();
    	final float[] vals = new float[nrows*ncols];
	final boolean[][] hasData = new boolean[nrows][ncols];
	int cnt = 0;
	for (int i=0; i<nrows; i++) {
	    if (Utils.interrupt) return null;
	    Utils.reportProgress((i*100)/(double)nrows);
	    for (int j=0; j<ncols; j++) {
		hasData[i][j] = grid.hasData(i,j);
		if (hasData[i][j])
		    vals[cnt++] = grid.eval(i,j);
	    }
	}
	int[] index = new int[cnt];
	for (int i=0; i<index.length; i++) index[i] = i;
	FloatIndexSort.sort1(index, 0, cnt, vals);
	double totWeight=0.0, sum=0.0;
	for (int i=0; i<cnt; i++)
	    totWeight += vals[i];
	for (int i=0; i<cnt; ) {
	    int j;
	    for (j=i+1; j<cnt; j++)
		if (vals[index[i]]!=vals[index[j]])
		    break;
	    sum += vals[index[i]] * (j-i);
	    while (i<j)
		vals[index[i++]] = (float) (100 * sum / totWeight);
	}
	return new Grid(grid.getDimension(), grid.getName()) {
		int cnt = 0;
		public boolean hasData(int r, int c) { return hasData[r][c]; }
		public float eval(int r, int c) { 
		    if (cnt >= vals.length)
			throw new RuntimeException("Project: unexpected reuse of cumulative grid");
		    return vals[cnt++]; 
		}
	    };
    }
    */

    private GridValue valueOf(Grid grid) {
	if (grid instanceof ClampedGrid) {
	    ClampedGrid clamped = (ClampedGrid) grid;
	    return new ClampedValue(valueOf(clamped.g), clamped);
	}
	if (grid instanceof ReversedGrid)
	    return new ReversedValue(valueOf(((ReversedGrid) grid).grid));
	if (variableValues==null) {
	    variableValues = new IdentityHashMap<Grid, VariableValue>();
	    orderedVariables = new ArrayList<VariableValue>();
	}
	VariableValue value = variableValues.get(grid);
	if (value==null) {
	    value = new VariableValue(grid, orderedVariables.size());
	    orderedVariables.add(value);
	    variableValues.put(grid, value);
	}
	return value;
    }

    private abstract class GridValue {
	abstract float eval(int r, int c, boolean clamp, PredictionState work);
	abstract int variableIndex();
    }
    private final class VariableValue extends GridValue {
	final Grid grid;
	final int index;
	VariableValue(Grid grid, int index) { this.grid=grid; this.index=index; }
	int variableIndex() { return index; }
	float eval(int r, int c, boolean clamp, PredictionState work) {
	    return work==null || work.input==null ? grid.eval(r,c) : work.input.variables[index][work.cell];
	}
    }
    private final class ClampedValue extends GridValue {
	final GridValue source;
	final ClampedGrid grid;
	ClampedValue(GridValue source, ClampedGrid grid) { this.source=source; this.grid=grid; }
	int variableIndex() { return source.variableIndex(); }
	float eval(int r, int c, boolean clamp, PredictionState work) {
	    float value = source.eval(r,c,clamp,work);
	    if (!clamp) return value;
	    if (value<grid.min) return (float) grid.min;
	    if (value>grid.max) return (float) grid.max;
	    return value;
	}
    }
    private final class ReversedValue extends GridValue {
	final GridValue source;
	ReversedValue(GridValue source) { this.source=source; }
	int variableIndex() { return source.variableIndex(); }
	float eval(int r, int c, boolean clamp, PredictionState work) { return -source.eval(r,c,clamp,work); }
    }
    private final class ReversedGrid extends Grid {
	final Grid grid;
	ReversedGrid(Grid grid) { super(grid.getDimension(), grid.name); this.grid=grid; }
	public float eval(int r, int c) { return -grid.eval(r,c); }
	public boolean hasData(int r, int c) { return grid.hasData(r,c); }
    }

    /** The same ordered feature program, with variable addresses bound to caller arrays. */
    private BufferFeature[] compileBufferFeatures(Pfeature[] features) {
	BufferFeature[] result = new BufferFeature[features.length];
	for (int i=0; i<features.length; i++) {
	    Pfeature original = features[i];
	    ScaledGrid scaled = original instanceof ScaledGrid ? (ScaledGrid) original : null;
	    Pfeature base = scaled == null ? original : scaled.g0;
	    BufferValue first, second = null;
	    double lower = 0, upper = 0;
	    int kind;
	    if (base instanceof LinearGrid) {
		kind = BufferFeature.LINEAR;
		first = bufferValue(((LinearGrid) base).value);
	    } else if (base instanceof ProductGrid) {
		kind = BufferFeature.PRODUCT;
		first = bufferValue(((ProductGrid) base).v0);
		second = bufferValue(((ProductGrid) base).v1);
		if (second == null) return null;
	    } else if (base instanceof SquareGrid) {
		kind = BufferFeature.SQUARE;
		first = bufferValue(((SquareGrid) base).v0);
	    } else if (base instanceof PolyhedralGrid) {
		kind = BufferFeature.POLYHEDRAL;
		first = bufferValue(((PolyhedralGrid) base).v0);
	    } else if (base instanceof ThresholdGrid) {
		kind = BufferFeature.THRESHOLD;
		first = bufferValue(((ThresholdGrid) base).v0);
		lower = ((ThresholdGrid) base).val;
	    } else if (base instanceof BinaryGrid) {
		kind = BufferFeature.CATEGORY;
		first = bufferValue(((BinaryGrid) base).v0);
		lower = ((BinaryGrid) base).val;
	    } else if (base instanceof HingeGrid) {
		kind = BufferFeature.HINGE;
		first = bufferValue(((HingeGrid) base).v0);
		lower = ((HingeGrid) base).min;
		upper = ((HingeGrid) base).max;
	    } else return null;
	    if (first == null) return null;
	    result[i] = new BufferFeature(kind, first, second, lower, upper, scaled != null,
			scaled == null ? 0 : scaled.min, scaled == null ? 0 : scaled.range);
	}
	return result;
    }

    private BufferValue bufferValue(GridValue value) {
	boolean reverse = value instanceof ReversedValue;
	if (reverse) value = ((ReversedValue) value).source;
	ClampedGrid bounds = value instanceof ClampedValue ? ((ClampedValue) value).grid : null;
	if (bounds != null) value = ((ClampedValue) value).source;
	if (!(value instanceof VariableValue)) return null;
	return new BufferValue(value.variableIndex(), reverse, bounds != null,
			bounds == null ? 0 : bounds.min, bounds == null ? 0 : bounds.max);
    }

    private static final class BufferValue {
	final int index;
	final boolean reverse, bounded;
	final double lower, upper;

	BufferValue(int index, boolean reverse, boolean bounded, double lower, double upper) {
	    this.index=index; this.reverse=reverse; this.bounded=bounded; this.lower=lower; this.upper=upper;
	}

	float eval(float[][] values, int cell, boolean clamp) {
	    float value = values[index][cell];
	    if (bounded && clamp) {
		if (value < lower) value = (float) lower;
		else if (value > upper) value = (float) upper;
	    }
	    return reverse ? -value : value;
	}
    }

    private static final class BufferFeature {
	static final int LINEAR=0, PRODUCT=1, SQUARE=2, POLYHEDRAL=3, THRESHOLD=4, CATEGORY=5, HINGE=6;
	final int kind;
	final BufferValue first, second;
	final boolean scaled;
	final double lower, upper, hingeRange, scaleMin, scaleRange;

	BufferFeature(int kind, BufferValue first, BufferValue second, double lower, double upper,
		      boolean scaled, double scaleMin, double scaleRange) {
	    this.kind=kind; this.first=first; this.second=second; this.lower=lower; this.upper=upper;
	    this.hingeRange=upper-lower; this.scaled=scaled; this.scaleMin=scaleMin; this.scaleRange=scaleRange;
	}

	double eval(float[][] values, int cell, boolean clamp) {
	    double x = first.eval(values,cell,clamp);
	    double feature;
	    switch (kind) {
	    case PRODUCT: feature=x*second.eval(values,cell,clamp); break;
	    case SQUARE: feature=x*x; break;
	    case POLYHEDRAL: feature=(x-x*x)/4.0; break;
	    case THRESHOLD: feature=x>=lower ? 1 : 0; break;
	    case CATEGORY: feature=x==lower ? 1 : 0; break;
	    case HINGE: feature=clamp && x>upper ? 1 : x<=lower ? 0 : (x-lower)/hingeRange; break;
	    default: feature=x; break;
	    }
	    if (!scaled) return feature;
	    double value = (feature-scaleMin)/scaleRange;
	    if (!clamp) return value;
	    if (value<0) return 0.0;
	    if (value>1) return 1.0;
	    return value;
	}
    }

    /**
     * Structure-of-Arrays, run-grouped evaluator for {@link BufferFeature} lists.
     * Pre-loads and clamps each unique environmental variable once per cell and
     * executes contiguous same-op runs in exact original feature order (0 ULP diff).
     */
    private static CompiledBufferProgram compileBufferProgram(BufferFeature[] buffered, double[] lambdas) {
	if (buffered == null || buffered.length == 0 || lambdas == null || lambdas.length != buffered.length)
	    return null;
	final int n = buffered.length;
	for (int i = 0; i < n; i++) {
	    if (!Double.isFinite(lambdas[i])) return null;
	}
	ArrayList<BufferValue> uniqueSlots = new ArrayList<BufferValue>();
	int[] firstBase = new int[n];
	boolean[] firstRev = new boolean[n];
	int[] secondBase = new int[n];
	boolean[] secondRev = new boolean[n];
	for (int i = 0; i < n; i++) {
	    BufferValue v1 = buffered[i].first;
	    firstBase[i] = internSlot(uniqueSlots, v1);
	    firstRev[i] = v1.reverse;
	    BufferValue v2 = buffered[i].second;
	    if (v2 != null) {
		secondBase[i] = internSlot(uniqueSlots, v2);
		secondRev[i] = v2.reverse;
	    } else {
		secondBase[i] = -1;
	    }
	}
	final int numSlots = uniqueSlots.size();
	int[] slotVarIdx = new int[numSlots];
	boolean[] slotBounded = new boolean[numSlots];
	double[] slotLower = new double[numSlots];
	double[] slotUpper = new double[numSlots];
	float[] slotLowerF = new float[numSlots];
	float[] slotUpperF = new float[numSlots];
	for (int s = 0; s < numSlots; s++) {
	    BufferValue bv = uniqueSlots.get(s);
	    slotVarIdx[s] = bv.index;
	    slotBounded[s] = bv.bounded;
	    slotLower[s] = bv.lower;
	    slotUpper[s] = bv.upper;
	    slotLowerF[s] = (float) bv.lower;
	    slotUpperF[s] = (float) bv.upper;
	}

	int[] fVar1 = new int[n];
	int[] fVar2 = new int[n];
	double[] fLower = new double[n];
	double[] fUpper = new double[n];
	double[] fHingeRange = new double[n];
	double[] fScaleMin = new double[n];
	double[] fScaleRange = new double[n];
	double[] fLambda = new double[n];
	int[] ops = new int[n];
	for (int i = 0; i < n; i++) {
	    BufferFeature bf = buffered[i];
	    fVar1[i] = firstRev[i] ? (firstBase[i] + numSlots) : firstBase[i];
	    fVar2[i] = secondBase[i] < 0 ? -1 : (secondRev[i] ? (secondBase[i] + numSlots) : secondBase[i]);
	    fLower[i] = bf.lower;
	    fUpper[i] = bf.upper;
	    fHingeRange[i] = bf.hingeRange;
	    fScaleMin[i] = bf.scaleMin;
	    fScaleRange[i] = bf.scaleRange;
	    fLambda[i] = lambdas[i];
	    if (bf.kind == BufferFeature.HINGE && !bf.scaled
		    && bf.lower < bf.upper && Double.isFinite(bf.hingeRange) && bf.hingeRange > 0.0) {
		ops[i] = CompiledBufferProgram.OP_HINGE_UNSCALED;
	    } else if (bf.kind == BufferFeature.LINEAR && bf.scaled) {
		ops[i] = CompiledBufferProgram.OP_LINEAR_SCALED;
	    } else if (bf.kind == BufferFeature.SQUARE && bf.scaled) {
		ops[i] = CompiledBufferProgram.OP_SQUARE_SCALED;
	    } else if (bf.kind == BufferFeature.PRODUCT && bf.scaled) {
		ops[i] = CompiledBufferProgram.OP_PRODUCT_SCALED;
	    } else if (bf.kind == BufferFeature.THRESHOLD && !bf.scaled) {
		ops[i] = CompiledBufferProgram.OP_THRESHOLD_UNSCALED;
	    } else if (bf.kind == BufferFeature.CATEGORY && !bf.scaled) {
		ops[i] = CompiledBufferProgram.OP_CATEGORY_UNSCALED;
	    } else {
		ops[i] = CompiledBufferProgram.OP_GENERAL;
	    }
	}

	int[] tmpOp = new int[n];
	int[] tmpStart = new int[n];
	int[] tmpEnd = new int[n];
	int runCount = 0;
	int idx = 0;
	while (idx < n) {
	    int op = ops[idx];
	    int start = idx++;
	    while (idx < n && ops[idx] == op) {
		idx++;
	    }
	    tmpOp[runCount] = op;
	    tmpStart[runCount] = start;
	    tmpEnd[runCount] = idx;
	    runCount++;
	}

	return new CompiledBufferProgram(
		numSlots, slotVarIdx, slotBounded, slotLower, slotUpper, slotLowerF, slotUpperF,
		fVar1, fVar2, fLower, fUpper, fHingeRange, fScaleMin, fScaleRange, fLambda, buffered,
		Arrays.copyOf(tmpOp, runCount), Arrays.copyOf(tmpStart, runCount),
		Arrays.copyOf(tmpEnd, runCount));
    }

    private static int internSlot(ArrayList<BufferValue> slots, BufferValue target) {
	long loBits = Double.doubleToRawLongBits(target.lower);
	long hiBits = Double.doubleToRawLongBits(target.upper);
	for (int i = 0; i < slots.size(); i++) {
	    BufferValue existing = slots.get(i);
	    if (existing.index == target.index
		    && existing.bounded == target.bounded
		    && (!target.bounded
			|| (Double.doubleToRawLongBits(existing.lower) == loBits
			    && Double.doubleToRawLongBits(existing.upper) == hiBits))) {
		return i;
	    }
	}
	slots.add(target);
	return slots.size() - 1;
    }

    private static final class CompiledBufferProgram {
	static final int OP_HINGE_UNSCALED = 0;
	static final int OP_LINEAR_SCALED = 1;
	static final int OP_SQUARE_SCALED = 2;
	static final int OP_PRODUCT_SCALED = 3;
	static final int OP_THRESHOLD_UNSCALED = 4;
	static final int OP_CATEGORY_UNSCALED = 5;
	static final int OP_GENERAL = 6;

	final int numSlots;
	final int[] slotVarIdx;
	final boolean[] slotBounded;
	final double[] slotLower, slotUpper;
	final float[] slotLowerF, slotUpperF;

	final int[] fVar1, fVar2;
	final double[] fLower, fUpper, fHingeRange, fScaleMin, fScaleRange, fLambda;
	final BufferFeature[] fallback;

	final int[] runOp, runStart, runEnd;

	CompiledBufferProgram(int numSlots, int[] slotVarIdx, boolean[] slotBounded,
			      double[] slotLower, double[] slotUpper, float[] slotLowerF, float[] slotUpperF,
			      int[] fVar1, int[] fVar2, double[] fLower, double[] fUpper, double[] fHingeRange,
			      double[] fScaleMin, double[] fScaleRange, double[] fLambda, BufferFeature[] fallback,
			      int[] runOp, int[] runStart, int[] runEnd) {
	    this.numSlots = numSlots;
	    this.slotVarIdx = slotVarIdx;
	    this.slotBounded = slotBounded;
	    this.slotLower = slotLower;
	    this.slotUpper = slotUpper;
	    this.slotLowerF = slotLowerF;
	    this.slotUpperF = slotUpperF;
	    this.fVar1 = fVar1;
	    this.fVar2 = fVar2;
	    this.fLower = fLower;
	    this.fUpper = fUpper;
	    this.fHingeRange = fHingeRange;
	    this.fScaleMin = fScaleMin;
	    this.fScaleRange = fScaleRange;
	    this.fLambda = fLambda;
	    this.fallback = fallback;
	    this.runOp = runOp;
	    this.runStart = runStart;
	    this.runEnd = runEnd;
	}

	int slotScratchLength() { return numSlots << 1; }

	double eval(float[][] values, int cell, boolean clamp, double[] slotVals) {
	    final int ns = numSlots;
	    if (clamp) {
		for (int s = 0; s < ns; s++) {
		    float v = values[slotVarIdx[s]][cell];
		    if (slotBounded[s]) {
			if (v < slotLower[s]) v = slotLowerF[s];
			else if (v > slotUpper[s]) v = slotUpperF[s];
		    }
		    slotVals[s] = v;
		    slotVals[s + ns] = -v;
		}
	    } else {
		for (int s = 0; s < ns; s++) {
		    float v = values[slotVarIdx[s]][cell];
		    slotVals[s] = v;
		    slotVals[s + ns] = -v;
		}
	    }

	    double sum = 0.0;
	    final int numRuns = runOp.length;
	    for (int r = 0; r < numRuns; r++) {
		final int start = runStart[r];
		final int end = runEnd[r];
		switch (runOp[r]) {
		case OP_HINGE_UNSCALED: {
		    if (clamp) {
			for (int i = start; i < end; i++) {
			    double val = Math.min(1.0, Math.max(0.0, (slotVals[fVar1[i]] - fLower[i]) / fHingeRange[i]));
			    sum += fLambda[i] * val;
			}
		    } else {
			for (int i = start; i < end; i++) {
			    double val = Math.max(0.0, (slotVals[fVar1[i]] - fLower[i]) / fHingeRange[i]);
			    sum += fLambda[i] * val;
			}
		    }
		    break;
		}
		case OP_LINEAR_SCALED: {
		    if (clamp) {
			for (int i = start; i < end; i++) {
			    double v = Math.min(1.0, Math.max(0.0, (slotVals[fVar1[i]] - fScaleMin[i]) / fScaleRange[i]));
			    sum += fLambda[i] * v;
			}
		    } else {
			for (int i = start; i < end; i++) {
			    sum += fLambda[i] * ((slotVals[fVar1[i]] - fScaleMin[i]) / fScaleRange[i]);
			}
		    }
		    break;
		}
		case OP_SQUARE_SCALED: {
		    if (clamp) {
			for (int i = start; i < end; i++) {
			    double x = slotVals[fVar1[i]];
			    double v = Math.min(1.0, Math.max(0.0, (x * x - fScaleMin[i]) / fScaleRange[i]));
			    sum += fLambda[i] * v;
			}
		    } else {
			for (int i = start; i < end; i++) {
			    double x = slotVals[fVar1[i]];
			    sum += fLambda[i] * ((x * x - fScaleMin[i]) / fScaleRange[i]);
			}
		    }
		    break;
		}
		case OP_PRODUCT_SCALED: {
		    if (clamp) {
			for (int i = start; i < end; i++) {
			    double v = Math.min(1.0, Math.max(0.0, (slotVals[fVar1[i]] * slotVals[fVar2[i]] - fScaleMin[i]) / fScaleRange[i]));
			    sum += fLambda[i] * v;
			}
		    } else {
			for (int i = start; i < end; i++) {
			    sum += fLambda[i] * ((slotVals[fVar1[i]] * slotVals[fVar2[i]] - fScaleMin[i]) / fScaleRange[i]);
			}
		    }
		    break;
		}
		case OP_THRESHOLD_UNSCALED: {
		    for (int i = start; i < end; i++) {
			if (slotVals[fVar1[i]] >= fLower[i]) sum += fLambda[i];
		    }
		    break;
		}
		case OP_CATEGORY_UNSCALED: {
		    for (int i = start; i < end; i++) {
			if (slotVals[fVar1[i]] == fLower[i]) sum += fLambda[i];
		    }
		    break;
		}
		default: {
		    for (int i = start; i < end; i++) {
			sum += fLambda[i] * fallback[i].eval(values, cell, clamp);
		    }
		    break;
		}
		}
	    }
	    return sum;
	}
    }

    abstract class Pfeature {
	double eval(int r, int c) { return eval(r,c,doClamp,null); }
	abstract double eval(int r, int c, boolean clamp, PredictionState work);
	abstract void markVariables(boolean[] required);
	String name;
    }
    class ProductGrid extends Pfeature {
	Grid g0, g1;
	final GridValue v0, v1;
	public ProductGrid(Grid g0, Grid g1) { this.g0=g0; this.g1=g1; v0=valueOf(g0); v1=valueOf(g1); }
	void markVariables(boolean[] required) { required[v0.variableIndex()] = required[v1.variableIndex()] = true; }
	double eval(int r, int c, boolean clamp, PredictionState work) {
	    return v0.eval(r,c,clamp,work) * (double) v1.eval(r,c,clamp,work);
	}
    }
    class SquareGrid extends Pfeature {
	Grid g0;
	final GridValue v0;
	public SquareGrid(Grid g0) { this.g0=g0; v0=valueOf(g0); }
	void markVariables(boolean[] required) { required[v0.variableIndex()] = true; }
	double eval(int r, int c, boolean clamp, PredictionState work) {
	    double val = v0.eval(r,c,clamp,work);
	    return val * val;
	}
    }
    class PolyhedralGrid extends Pfeature {
	Grid g0;
	final GridValue v0;
	public PolyhedralGrid(Grid g0) { this.g0=g0; v0=valueOf(g0); }
	void markVariables(boolean[] required) { required[v0.variableIndex()] = true; }
	double eval(int r, int c, boolean clamp, PredictionState work) {
	    double val = v0.eval(r,c,clamp,work);
	    return (val - val * val)/4.0;
	}
    }
    class LinearGrid extends Pfeature {
	Grid g;
	final GridValue value;
	public LinearGrid(Grid g) { this.g=g; value=valueOf(g); }
	void markVariables(boolean[] required) { required[value.variableIndex()] = true; }
	double eval(int r, int c, boolean clamp, PredictionState work) { return value.eval(r,c,clamp,work); }
    }
    class BinaryGrid extends Pfeature {
	Grid g0;  
	double val;
	final GridValue v0;
	public BinaryGrid(Grid g0, double val) { this.g0=g0; this.val = val; v0=valueOf(g0); }
	void markVariables(boolean[] required) { required[v0.variableIndex()] = true; }
	double eval(int r, int c, boolean clamp, PredictionState work) { return (v0.eval(r,c,clamp,work) == val) ? 1 : 0; }
    }
    class ThresholdGrid extends Pfeature {
	Grid g0;
	double val;
	final GridValue v0;
	public ThresholdGrid(Grid g0, double val) { this.g0=g0; this.val = val; v0=valueOf(g0); }
	void markVariables(boolean[] required) { required[v0.variableIndex()] = true; }
	double eval(int r, int c, boolean clamp, PredictionState work) { return (v0.eval(r,c,clamp,work) >= val) ? 1 : 0; }
    }
    class HingeGrid extends Pfeature {
	Grid g0;
	double min, max;
	final double range;
	final GridValue v0;

	public HingeGrid(Grid g0, double min, double max) { 
	    this.g0=g0; 
	    this.min = min;
	    this.max = max;
	    range = max-min;
	    v0 = valueOf(g0);
	}
	void markVariables(boolean[] required) { required[v0.variableIndex()] = true; }
	double eval(int r, int c, boolean clamp, PredictionState work) {
	    double x = v0.eval(r,c,clamp,work);
	    double val = (x <= min) ? 0.0 : (x-min)/range;
	    if (!clamp) return val;
	    if (x>max) return 1.0;
	    return val;
	}
    }
    class ClampedGrid extends Grid {
	double min, max;
	Grid g;
	public ClampedGrid(Grid g, double min, double max) {
	    this.g = g; this.min = min; this.max = max;
	}
	public boolean hasData(int r, int c) { return g.hasData(r,c); }
	public boolean wouldClamp(int r, int c) {
	    if (!hasData(r,c)) return false;
	    float val = g.eval(r,c);
	    return (val<min) || (val>max);
	}
	public float eval(int r, int c) {
	    float val = g.eval(r,c);
	    if (!doClamp) return val;
	    if (val<min) return (float) min;
	    if (val>max) return (float) max;
	    return val;
	}
    }
    class ScaledGrid extends Pfeature {
	Pfeature g0;
	double min, max;
	final double range;
	public ScaledGrid(Pfeature g0, double min, double max) {
	    this.g0 = g0; this.min = min; this.max = max;
	    range = max-min;
	}
	void markVariables(boolean[] required) { g0.markVariables(required); }
	double eval(int r, int c, boolean clamp, PredictionState work) {
	    double val = ((g0.eval(r,c,clamp,work) - min) / range);
	    if (!clamp) return val;
	    if (val<0) return 0.0;
	    if (val>1) return 1.0;
	    return val;
	}
    }

    public static void main(String args[]) {
	if (args.length < 3) {
	    System.out.println("Usage: density.Project lambdaFile gridDir outFile [args]");
	    System.exit(0);
	}
	String lambdaFile = args[0];
	String gridDir = args[1];
	String outFile = args[2];
	try {
	    Params params = new Params();
	    Utils.applyStaticParams(params);
	    if (args.length>3) {
		String[] subargs = new String[args.length-3];
		for (int i=0; i<subargs.length; i++)
		    subargs[i] = args[i+3];
		params.readFromArgs(subargs);
	    }
	    String clampout = params.getboolean("writeClampGrid") ? 
		outFile.substring(0, outFile.length()-4) + "_clamping" + outFile.substring(outFile.length()-4):
		null;
	    Project project = new Project(params);
	    project.doProject(lambdaFile, gridDir, outFile, clampout);
	}
	catch (IOException e) {
	    System.out.println("Error: " + e.toString());
	    System.exit(1);
	}
    }


    public static double[][] readCumulativeIndex(String filename) throws IOException {
	final ArrayList raw = new ArrayList(), cumulative = new ArrayList();
	final Csv csv = new Csv(filename);
	csv.apply(csv.new Applier() {
		public void process() {
		    String[] fields = csv.getCurrentRecord();
		    raw.add(new Double(Double.parseDouble(fields[0].replaceAll(",", "."))));
		    cumulative.add(new Double(Double.parseDouble(fields[1].replaceAll(",", "."))));
		}});
	return rawcumaa2raw2cum(raw, cumulative);
    }

    static double[][] rawcumaa2raw2cum(ArrayList raw, ArrayList cumulative) {
	return new double[][] { Utils.doubleArrayList2Array(raw), 
				Utils.doubleArrayList2Array(cumulative) };
    }

    static double interpolateCumulative(double[][] raw2cum, double t) {
	return interpolateCumulative(raw2cum[0], raw2cum[1], t);
    }
    static double interpolateCumulative(double[] raw, double[] cumulative, double t) {
	int index = Arrays.binarySearch(raw, t);
	if (index>=0) return cumulative[index];
	index = -index - 1;
	if (index==0)
	    return (t / raw[0]) * cumulative[0];
	if (index==raw.length) return cumulative[raw.length-1];
	double frac = (t-raw[index-1]) / (raw[index] - raw[index-1]);
	double result = cumulative[index-1] + frac * (cumulative[index] - cumulative[index-1]);
	return result;
    }
}
