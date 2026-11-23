package density;

import density.backend.FilesEx;
import density.backend.Json;
import density.backend.ModelBundle;
import java.io.*;
import java.net.URISyntaxException;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/** Independent bounded-memory projection. ASC/MXE resume may rescan source prefixes. */
public final class ResumableProjection {
    private ResumableProjection() {}
    private static final String REQUEST="projection-request.json", STATE="projection-state.json", RESULT="projection-result.json";
    private static final String READER_ACCESS="Native LazyGrid sequential readers: resume may reread/decompress ASC/MXE prefixes; no random-seek guarantee.";
    private static final int NODATA=-9999;
    private static final Set<String> OWNER_FILES=new HashSet<String>(Arrays.asList("request.json","status.json","result.json",".job.lock","CANCEL","stdout.log","stderr.log"));

    private static Map<String,Object> map(Object... values) {
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        for(int i=0;i<values.length;i+=2) result.put((String)values[i],values[i+1]);
        return result;
    }
    private static String string(Object value,String name) {
        if(!(value instanceof String) || ((String)value).length()==0) throw new IllegalArgumentException("Expected nonempty string: "+name);
        return (String)value;
    }
    private static void keys(Map<String,Object> value,String... allowed) {
        Set<String> set=new HashSet<String>(Arrays.asList(allowed));
        for(String key:value.keySet()) if(!set.contains(key)) throw new IllegalArgumentException("Unknown field: "+key);
    }
    private static int positive(Object value,String name) {
        if(!(value instanceof Number)) throw new IllegalArgumentException("Expected positive integer: "+name);
        double number=((Number)value).doubleValue();
        if(!Double.isFinite(number) || number!=Math.rint(number) || number<1 || number>Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid "+name);
        return (int)number;
    }
    private static Path absolute(Object value,String name) {
        Path path=Paths.get(string(value,name));
        if(!path.isAbsolute()) throw new IllegalArgumentException("Expected absolute path: "+name);
        return path.toAbsolutePath().normalize();
    }
    private static List<?> list(Object value,String name) {
        if(!(value instanceof List) || ((List<?>)value).isEmpty()) throw new IllegalArgumentException("Expected nonempty list: "+name);
        return (List<?>)value;
    }
    private static String id(Object value,Set<String> seen) {
        String id=string(value,"id"), folded=id.toLowerCase(Locale.ROOT);
        if(!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}") || folded.matches("con|prn|aux|nul|com[1-9]|lpt[1-9]") || !seen.add(folded))
            throw new IllegalArgumentException("Unsafe or duplicate ID (case insensitive): "+id);
        return id;
    }
    private static final class Product {
        final String id,kind,format; final double threshold;
        Product(Map<String,Object> value,Set<String> seen,String scale) {
            keys(value,"id","kind","format","threshold","thresholdScale");
            id=id(value.get("id"),seen); kind=string(value.get("kind"),"kind"); format=string(value.get("format"),"format");
            if(!Arrays.asList("continuous","clamping","binary").contains(kind)) throw new IllegalArgumentException("Unknown product kind: "+kind);
            if(!Arrays.asList("asc","mxe","grd","bil").contains(format)) throw new IllegalArgumentException("Unknown native product format: "+format);
            if(binary()) {
                if(!(value.get("threshold") instanceof Number) || !Double.isFinite(((Number)value.get("threshold")).doubleValue())) throw new IllegalArgumentException("Binary threshold must be finite");
                threshold=((Number)value.get("threshold")).doubleValue();
                if(!scale.equals(value.get("thresholdScale"))) throw new IllegalArgumentException("thresholdScale must equal effective outputformat: "+scale);
            } else {
                threshold=0;
                if(value.containsKey("threshold") || value.containsKey("thresholdScale")) throw new IllegalArgumentException("Thresholds apply only to binary products");
            }
        }
        boolean binary(){return kind.equals("binary");}
    }
    private static final class Scenario {
        final String id; final LinkedHashMap<String,ProjectionRaster> layers=new LinkedHashMap<String,ProjectionRaster>();
        final PreparedInputs prepared;
        ProjectionRaster prior; GridDimension dimension; String crs;
        Scenario(Map<String,Object> value,Set<String> ids,List<String> variables,Path output,int blockRows,boolean clamp)throws IOException {
            keys(value,"id","layers","preparedInputs","inputVerification","prior","crs"); id=id(value.get("id"),ids);
            crs=value.containsKey("crs") ? ProjectionRaster.normalizeCrs(string(value.get("crs"),"crs")) : null;
            if (value.containsKey("preparedInputs")) {
                if (value.containsKey("layers")) throw new IllegalArgumentException("Specify either layers or preparedInputs");
                String verification = value.containsKey("inputVerification") ? string(value.get("inputVerification"),"inputVerification") : "sha256";
                prepared = PreparedInputs.open(absolute(value.get("preparedInputs"),"preparedInputs"), verification,
                        new HashSet<String>(variables));
                if (prepared.directory.startsWith(output)) throw new IOException("Prepared inputs must be outside the owned output directory");
                if (prepared.crs != null) {
                    if (crs != null && !crs.equals(prepared.crs)) throw new IOException("Prepared input and scenario CRS differ");
                    crs = prepared.crs;
                }
                for (String name : variables) {
                    ProjectionRaster raster = prepared.rasters.get(name);
                    checkRaster(raster, output);
                    layers.put(name, raster);
                }
            } else {
                prepared = null;
                if (value.containsKey("inputVerification")) throw new IllegalArgumentException("inputVerification requires preparedInputs");
                Map<String,Object> requested = Json.object(value.get("layers"));
                if (!requested.keySet().equals(new HashSet<String>(variables))) throw new IllegalArgumentException("Scenario layers must cover exactly all model variables: " + variables);
                for (String name : variables) {
                    ProjectionRaster raster = new ProjectionRaster(absolute(requested.get(name),"layer " + name));
                    checkRaster(raster, output);
                    layers.put(name, raster);
                }
            }
            if(value.containsKey("prior")) { prior=new ProjectionRaster(absolute(value.get("prior"),"prior")); checkRaster(prior,output); }
            long cells=(long)Math.min(blockRows,dimension.nrows)*dimension.ncols;
            long sources=variables.size()+(prior==null?0:1);
            long estimate=cells*(4*sources+4+(clamp?4:0)+2)+(long)dimension.ncols*4*sources+1024L*1024;
            long available=Runtime.getRuntime().maxMemory()-Runtime.getRuntime().totalMemory()+Runtime.getRuntime().freeMemory();
            if(cells>Integer.MAX_VALUE-8 || estimate<0 || estimate>Runtime.getRuntime().maxMemory()/3 || estimate>available/2)
                throw new IllegalArgumentException("blockRows/columns/variables exceed safe heap budget; reduce blockRows (estimated bytes="+estimate+")");
        }
        private void checkRaster(ProjectionRaster raster,Path output)throws IOException {
            for(Path file:raster.files) if(file.startsWith(output)) throw new IOException("Projection inputs must be outside the owned output directory");
            if(dimension==null) dimension=raster.dimension;
            else if(!dimension.equals(raster.dimension)) throw new IOException("Scenario layers/prior have mismatched dimensions, bounds or resolution: "+raster.path);
            if(raster.crs!=null) {
                if(crs!=null && !crs.equals(raster.crs)) throw new IOException("Scenario CRS declarations/prj do not match: "+raster.path);
                crs=raster.crs;
            }
        }
        Map<String,Object> identity() {
            Map<String,Object> values=map(); for(Map.Entry<String,ProjectionRaster> layer:layers.entrySet()) values.put(layer.getKey(),layer.getValue().identity());
            Map<String,Object> record = map("id",id,"layers",values,"prior",prior==null?null:prior.identity(),"crs",crs==null?"unknown":crs,
                    "geometry",map("rows",dimension.nrows,"columns",dimension.ncols,"xllcorner",dimension.xllcorner,"yllcorner",dimension.yllcorner,"cellsize",dimension.cellsize));
            if (prepared != null) record.put("preparedInputCacheId", prepared.cacheId);
            return record;
        }
    }
    private static final class Plan {
        final Map<String,Object> request,options,identity; final ModelBundle model; final Path output;
        final int blockRows; final List<Scenario> scenarios=new ArrayList<Scenario>(); final List<Product> products=new ArrayList<Product>(); final String fingerprint;
        final boolean clamp;
        @SuppressWarnings("unchecked")
        Plan(Map<String,Object> source)throws IOException {
            request=Json.object(Json.parse(Json.stringify(source)));
            keys(request,"schemaVersion","model","outputDirectory","blockRows","options","scenarios","products");
            if(!"1".equals(Json.stringify(request.get("schemaVersion")))) throw new IllegalArgumentException("Unsupported projection schemaVersion");
            output=absolute(request.get("outputDirectory"),"outputDirectory"); blockRows=positive(request.get("blockRows"),"blockRows");
            Path modelPath=absolute(request.get("model"),"model");
            if(modelPath.startsWith(output)) throw new IOException("Model must be outside the owned output directory");
            model=ModelBundle.open(modelPath);
            Map<String,Object> defaults=Json.object(model.manifest().get("predictionDefaults"));
            Map<String,Object> overrides=request.containsKey("options")?Json.object(request.get("options")):map();
            // validateDefaults inserts cloglog; only explicitly requested keys belong in the override merge.
            Map<String,Object> checked=ModelBundle.validateDefaults(overrides); Set<String> seen=new HashSet<String>();
            for(String key:overrides.keySet()) { String lower=key.toLowerCase(Locale.ROOT); if(!seen.add(lower)) throw new IllegalArgumentException("Duplicate option: "+key); defaults.put(lower,checked.get(lower)); }
            options=ModelBundle.validateDefaults(defaults);
            if("cumulative".equals(options.get("outputformat")) && !Json.object(model.manifest().get("files")).containsKey("model_omission.csv")) throw new IOException("Cumulative output requires a declared model_omission.csv");
            Set<String> productIds=new HashSet<String>(); boolean hasClamp=false;
            for(Object value:list(request.get("products"),"products")) { Product product=new Product(Json.object(value),productIds,(String)options.get("outputformat")); products.add(product); hasClamp |= product.kind.equals("clamping"); }
            clamp=hasClamp; Set<String> scenarioIds=new HashSet<String>();
            List<String> variables=(List<String>)(List<?>)model.manifest().get("variables");
            List<Object> inputs=new ArrayList<Object>();
            for(Object value:list(request.get("scenarios"),"scenarios")) { Scenario scenario=new Scenario(Json.object(value),scenarioIds,variables,output,blockRows,clamp); scenarios.add(scenario); inputs.add(scenario.identity()); }
            identity=map("schemaVersion",1,"engine",map("version",Utils.getVersion(),"codeSha256",codeIdentity()),"model",model.manifest(),"request",request,"effectiveOptions",options,"inputs",inputs);
            fingerprint=FilesEx.sha256(Json.stringify(identity).getBytes(StandardCharsets.UTF_8));
        }
    }
    private static String codeIdentity()throws IOException {
        try {
            Path location=Paths.get(ResumableProjection.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if(Files.isRegularFile(location)) return FilesEx.sha256(location);
            Map<String,Object> classes=map();
            try(java.util.stream.Stream<Path> files=Files.walk(location.resolve("density"))) {
                for(Iterator<Path> it=files.iterator();it.hasNext();) { Path path=it.next(); if(Files.isRegularFile(path) && path.toString().endsWith(".class")) classes.put(location.relativize(path).toString(),FilesEx.sha256(path)); }
            }
            return FilesEx.sha256(Json.stringify(classes).getBytes(StandardCharsets.UTF_8));
        } catch(URISyntaxException e) { throw new IOException("Cannot identify engine code",e); }
    }
    private static void noSymlinks(Path output)throws IOException {
        Path cursor=output.toAbsolutePath().normalize();
        while(cursor!=null) { if(Files.isSymbolicLink(cursor)) throw new IOException("Symlinked output path: "+cursor); cursor=cursor.getParent(); }
    }
    private static void checkDirectory(Path output)throws IOException {
        noSymlinks(output);
        if(Files.exists(output) && !Files.isDirectory(output)) throw new IOException("Output directory is not a directory");
        boolean owned=Files.isRegularFile(output.resolve(REQUEST),LinkOption.NOFOLLOW_LINKS);
        if(Files.isDirectory(output)) try(DirectoryStream<Path> entries=Files.newDirectoryStream(output)) {
            for(Path file:entries) {
                String name=file.getFileName().toString();
                boolean allowed=OWNER_FILES.contains(name) || name.equals(".projection.lock") || (owned && (name.equals(REQUEST)||name.equals(STATE)||name.equals(RESULT)||name.equals("scenarios")||name.matches("\\.json-.*\\.tmp")));
                if(!allowed || Files.isSymbolicLink(file)) throw new IOException("Output contains unrelated or symlinked content: "+file);
            }
        }
        Files.createDirectories(output);
    }
    private static final class Lock implements Closeable {
        final FileChannel channel; final FileLock lock;
        Lock(Path output)throws IOException {
            channel=FileChannel.open(output.resolve(".projection.lock"),StandardOpenOption.WRITE,StandardOpenOption.CREATE);
            FileLock acquired;
            try { acquired=channel.tryLock(); }
            catch(OverlappingFileLockException e) { channel.close(); throw new IOException("Projection directory is locked",e); }
            catch(IOException e) { channel.close(); throw e; }
            if(acquired==null) { channel.close(); throw new IOException("Projection directory is locked"); }
            lock=acquired;
        }
        public void close()throws IOException { try { lock.release(); } finally { channel.close(); } }
    }
    private static boolean cancelled(Path output) { return Thread.currentThread().isInterrupted() || Files.exists(output.resolve("CANCEL")); }
    private static void safeState(Path path,Object value)throws IOException {
        boolean interrupted=Thread.interrupted();
        try { FilesEx.writeJson(path,value); } finally { if(interrupted) Thread.currentThread().interrupt(); }
    }

    /**
     * Cancellation returns status=cancelled at block boundaries and preserves the
     * interrupt flag. An interrupt arriving during NIO raises CancellationException;
     * committed checkpoints remain resumable in either case.
     */
    public static Map<String,Object> run(Map<String,Object> request)throws IOException {
        long started=System.nanoTime(); boolean initialInterrupt=Thread.interrupted();
        try {
            Plan plan=new Plan(request); long prepared=System.nanoTime(); checkDirectory(plan.output);
            try(Lock ignored=new Lock(plan.output)) {
                Map<String,Object> owner=map("fingerprint",plan.fingerprint,"requestId",plan.fingerprint,"identity",plan.identity);
                Path requestFile=plan.output.resolve(REQUEST);
                if(Files.exists(requestFile)) {
                    Map<String,Object> existing=FilesEx.readJson(requestFile);
                    if(!plan.fingerprint.equals(existing.get("fingerprint")) || !Json.stringify(plan.identity).equals(Json.stringify(existing.get("identity")))) throw new IOException("Projection request or input identity differs from owned checkpoint");
                } else FilesEx.writeJson(requestFile,owner);
                Path stateFile=plan.output.resolve(STATE), resultFile=plan.output.resolve(RESULT);
                Map<String,Object> state=Files.exists(stateFile)?FilesEx.readJson(stateFile):map("fingerprint",plan.fingerprint,"blocks",map(),"checkpointsCleaned",false);
                if(!plan.fingerprint.equals(state.get("fingerprint"))) throw new IOException("Projection checkpoint identity mismatch");
                if(Files.exists(resultFile)) {
                    Map<String,Object> complete=FilesEx.readJson(resultFile);
                    if(plan.fingerprint.equals(complete.get("fingerprint")) && "completed".equals(complete.get("status")) && finalArtifactsValid(plan.output,plan.identity,complete.get("artifacts"))) {
                        complete.put("computedBlocks",0); complete.put("reusedBlocks",totalBlocks(plan)); complete.put("timings",map("prepareMillis",millis(prepared-started),"totalMillis",millis(System.nanoTime()-started)));
                        return complete;
                    }
                }
                if(initialInterrupt) Thread.currentThread().interrupt();
                Map<String,Object> blocks=Json.object(state.get("blocks"));
                state.put("status","running"); safeState(stateFile,state);
                long computed=0,reused=0,valid=0,missing=0; List<Object> scenarioResults=new ArrayList<Object>(), artifacts=new ArrayList<Object>();
                for(Scenario scenario:plan.scenarios) {
                    long scenarioValid=0,scenarioMissing=0,scenarioComputed=0,scenarioReused=0;
                    if(cancelled(plan.output)) return cancel(plan,state,computed,reused,valid,missing,scenarioResults,started,prepared);
                    Project project=new Project(params(plan.options)); project.mapping=true; project.varmap=new HashMap();
                    if(scenario.prior!=null) project.priorDistribution=new Grid(scenario.dimension,"prior") { public boolean hasData(int r,int c){return true;} public float eval(int r,int c){return 1;} };
                    PredictionKernel kernel=(PredictionKernel)project.projectGridForFile(plan.model.lambdas().toString(),null,plan.clamp)[0];
                    int numericLayers;
                    try (BlockSources buffers = new BlockSources(scenario, kernel, plan.blockRows, plan.clamp)) {
                        numericLayers = buffers.numericLayers;
                        // Defer source streams until some block actually needs prediction.
                        for(int row=0,index=0;row<scenario.dimension.nrows;index++) {
                            int rows=Math.min(plan.blockRows,scenario.dimension.nrows-row), length=rows*scenario.dimension.ncols;
                            if(cancelled(plan.output)) return cancel(plan,state,computed,reused,valid,missing,scenarioResults,started,prepared);
                            String blockId=scenario.id+"/"+blockName(index); Object old=blocks.get(blockId);
                            Map<String,Object> block=old instanceof Map?Json.object(old):null;
                            if(validBlock(plan,scenario,index,length,block)) { reused++; scenarioReused++; }
                            else {
                                buffers.predict(row, rows);
                                float[] predictions = buffers.predictions, clamping = buffers.clamping;
                                boolean[] outputMask = buffers.outputMask;
                                if(cancelled(plan.output)) return cancel(plan,state,computed,reused,valid,missing,scenarioResults,started,prepared);
                                long blockValid=0;for(int i=0;i<length;i++)if(outputMask[i])blockValid++;
                                List<Object> files=new ArrayList<Object>();
                                for(Product product:plan.products) {
                                    Path path=inside(plan.output,chunkPath(scenario,index,product)); Files.createDirectories(path.getParent());
                                    Path temp=Files.createTempFile(path.getParent(),".chunk-",".tmp");
                                    try {
                                        try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                                            for(int i=0;i<length;i++) {
                                                if(product.binary()) out.writeByte(!outputMask[i]?2:predictions[i]<product.threshold?0:1);
                                                else out.writeFloat(outputMask[i]?(product.kind.equals("clamping")?clamping[i]:predictions[i]):NODATA);
                                            }
                                        }
                                        commit(temp,path); files.add(record(plan.output,path));
                                    } finally { Files.deleteIfExists(temp); }
                                }
                                block=map("firstRow",row,"rows",rows,"cells",length,"validCells",blockValid,"missingCells",(long)length-blockValid,"files",files);
                                blocks.put(blockId,block); state.put("checkpointsCleaned",false); safeState(stateFile,state); computed++;scenarioComputed++;
                            }
                            long bv=((Number)block.get("validCells")).longValue(),bm=((Number)block.get("missingCells")).longValue();
                            valid+=bv;missing+=bm;scenarioValid+=bv;scenarioMissing+=bm;row+=rows;
                        }
                    }
                    if(cancelled(plan.output)) return cancel(plan,state,computed,reused,valid,missing,scenarioResults,started,prepared);
                    for(Product product:plan.products) artifacts.addAll(export(plan,scenario,product));
                    scenarioResults.add(map("id",scenario.id,"status","completed","blocks",(scenario.dimension.nrows+(long)plan.blockRows-1)/plan.blockRows,"computedBlocks",scenarioComputed,"reusedBlocks",scenarioReused,"validCells",scenarioValid,"missingCells",scenarioMissing,"crs",scenario.crs==null?"unknown":scenario.crs,
                            "numericLayers", numericLayers, "maskLayers", scenario.layers.size(), "inputVerification", scenario.prepared==null ? "full-audit" : scenario.prepared.verification));
                }
                // Inputs must stay immutable throughout a run, including source metadata.
                verifyInputs(plan);
                if(!finalArtifactsValid(plan.output,plan.identity,artifacts)) throw new IOException("Final product validation failed");
                Map<String,Object> result=result(plan,"completed",computed,reused,valid,missing,scenarioResults,artifacts,started,prepared);
                FilesEx.writeJson(resultFile,result); state.put("status","completed");safeState(stateFile,state);return result;
            }
        } catch(ClosedByInterruptException interrupted) {
            java.util.concurrent.CancellationException cancelled=new java.util.concurrent.CancellationException("Projection interrupted during checkpoint I/O");
            cancelled.initCause(interrupted);throw cancelled;
        } finally { if(initialInterrupt) Thread.currentThread().interrupt(); }
    }
    private static long millis(long nanos) { return nanos/1000000; }
    private static long totalBlocks(Plan plan) { long result=0;for(Scenario scenario:plan.scenarios)result+=(scenario.dimension.nrows+(long)plan.blockRows-1)/plan.blockRows;return result; }
    private static Params params(Map<String,Object> options) {
        Params params=new Params();for(Map.Entry<String,Object> option:options.entrySet())params.setValue(option.getKey(),option.getValue().toString());return params;
    }
    private static final class BlockSources implements Closeable {
        private final Scenario scenario;
        private final PredictionKernel kernel;
        private final PredictionState state;
        private final String[] names;
        private final boolean[] required;
        private final LazyGrid[] readers;
        private final int capacity, columns, numericLayers;
        private final boolean writeClamping;
        private float[][] values;
        private float[] prior, predictions, clamping;
        private boolean[] mask, outputMask;
        private LazyGrid priorReader;
        private PreparedInputs.MaskReader preparedMask;

        BlockSources(Scenario scenario, PredictionKernel kernel, int blockRows, boolean writeClamping) {
            this.scenario = scenario;
            this.kernel = kernel;
            this.writeClamping = writeClamping;
            state = kernel.newState();
            names = kernel.variableNames();
            required = kernel.numericVariables();
            if (scenario.prepared == null) Arrays.fill(required, true);
            int layers = 0;
            for (boolean opened : required) if (opened) layers++;
            numericLayers = layers;
            readers = new LazyGrid[names.length];
            columns = scenario.dimension.ncols;
            capacity = Math.min(blockRows, scenario.dimension.nrows) * columns;
        }

        private void open() throws IOException {
            if (scenario.prepared != null) preparedMask = scenario.prepared.maskReader();
            values = new float[names.length][];
            float[] unused = numericLayers == names.length ? null : new float[capacity];
            for (int i = 0; i < names.length; i++) {
                if (required[i]) readers[i] = new LazyGrid(scenario.layers.get(names[i]).path.toString());
                values[i] = required[i] ? new float[capacity] : unused;
            }
            if (scenario.prior != null) {
                priorReader = new LazyGrid(scenario.prior.path.toString());
                prior = new float[capacity];
            }
            mask = new boolean[capacity];
            outputMask = new boolean[capacity];
            predictions = new float[capacity];
            clamping = writeClamping ? new float[capacity] : null;
        }

        void predict(int firstRow, int rows) throws IOException {
            if (values == null) open();
            if (preparedMask != null) preparedMask.readBlock(firstRow, rows, mask);
            else Arrays.fill(mask, 0, rows * columns, true);
            for (int i = 0; i < readers.length; i++)
                if (readers[i] != null) read(readers[i], firstRow, rows, values[i]);
            if (priorReader != null) read(priorReader, firstRow, rows, prior);
            kernel.evaluateBlock(new PredictionInput(values, mask, prior, firstRow, 0, rows, columns),
                    new PredictionOutput(predictions, clamping, outputMask, 0), state);
        }

        private void read(LazyGrid source, int firstRow, int rows, float[] target) throws IOException {
            float nodata = (float) source.NODATA_value;
            for (int row = firstRow, offset = 0; row < firstRow + rows; row++, offset += columns) {
                float[] values = source.rowValues(row);
                System.arraycopy(values, 0, target, offset, columns);
                for (int col = 0; col < columns; col++) if (values[col] == nodata) mask[offset + col] = false;
            }
        }

        public void close() throws IOException {
            IOException failure = null;
            for (LazyGrid reader : readers) if (reader != null) try { reader.close(); }
            catch (IOException error) { failure = appendFailure(failure, error); }
            if (priorReader != null) try { priorReader.close(); }
            catch (IOException error) { failure = appendFailure(failure, error); }
            if (preparedMask != null) try { preparedMask.close(); }
            catch (IOException error) { failure = appendFailure(failure, error); }
            if (failure != null) throw failure;
        }

        private static IOException appendFailure(IOException first, IOException next) {
            if (first == null) return next;
            first.addSuppressed(next);
            return first;
        }
    }
    private static String blockName(int block) { return String.format(Locale.ROOT,"%08d",block); }
    private static String chunkPath(Scenario scenario,int block,Product product) { return "scenarios/"+scenario.id+"/chunks/"+blockName(block)+"/"+product.id+".chunk"; }
    private static Path inside(Path output,String relative)throws IOException { Path path=FilesEx.resolveInside(output,relative);noSymlinks(path);return path; }
    private static Map<String,Object> record(Path output,Path path)throws IOException {
        return map("path",path.toAbsolutePath().toString(),"relativePath",output.relativize(path).toString().replace('\\','/'),"bytes",Files.size(path),"sha256",FilesEx.sha256(path));
    }
    private static boolean artifactValid(Path output,Map<String,Object> artifact)throws IOException {
        Object rel=artifact.get("relativePath"); if(!(rel instanceof String) || !(artifact.get("bytes") instanceof Number) || !(artifact.get("sha256") instanceof String)) return false;
        Path path=inside(output,(String)rel);
        if(!path.toString().equals(artifact.get("path"))) return false;
        return Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && Files.size(path)==((Number)artifact.get("bytes")).longValue() && FilesEx.sha256(path).equals(artifact.get("sha256"));
    }
    private static boolean artifactsValid(Path output,Object values)throws IOException {
        if(!(values instanceof List) || ((List<?>)values).isEmpty()) return false;
        for(Object value:(List<?>)values) if(!(value instanceof Map) || !artifactValid(output,Json.object(value))) return false;
        return true;
    }
    private static boolean finalArtifactsValid(Path output,Map<String,Object> identity,Object values)throws IOException {
        if(!artifactsValid(output,values))return false;
        Set<String> expected=new HashSet<String>();
        List<?> products=(List<?>)Json.object(identity.get("request")).get("products");
        for(Object input:(List<?>)identity.get("inputs")) {
            Map<String,Object> scenario=Json.object(input);String prefix="scenarios/"+scenario.get("id")+"/products/";
            for(Object value:products) {
                Map<String,Object> product=Json.object(value);String stem=prefix+product.get("id"),format=(String)product.get("format");
                expected.add(stem+"."+format);
                if(format.equals("grd"))expected.add(stem+".gri");
                if(format.equals("bil"))expected.add(stem+".hdr");
                if(!"unknown".equals(scenario.get("crs")))expected.add(stem+".prj");
            }
        }
        Set<String> actual=new HashSet<String>();
        for(Object value:(List<?>)values)if(!actual.add((String)Json.object(value).get("relativePath")))return false;
        return actual.equals(expected);
    }
    private static boolean validBlock(Plan plan,Scenario scenario,int index,int length,Map<String,Object> block)throws IOException {
        if(block==null || !(block.get("cells") instanceof Number) || ((Number)block.get("cells")).intValue()!=length || !(block.get("validCells") instanceof Number) || !(block.get("missingCells") instanceof Number) || !(block.get("files") instanceof List)) return false;
        long valid=((Number)block.get("validCells")).longValue(),missing=((Number)block.get("missingCells")).longValue();if(valid<0||missing<0||valid+missing!=length)return false;
        List<?> records=(List<?>)block.get("files");if(records.size()!=plan.products.size())return false;
        for(int i=0;i<records.size();i++) {
            if(!(records.get(i) instanceof Map))return false;Map<String,Object> file=Json.object(records.get(i)); Product product=plan.products.get(i);
            if(!chunkPath(scenario,index,product).equals(file.get("relativePath")) || !(file.get("bytes") instanceof Number) || ((Number)file.get("bytes")).longValue()!=(long)length*(product.binary()?1:4) || !artifactValid(plan.output,file))return false;
        }
        return true;
    }
    private static void commit(Path temp,Path target)throws IOException {
        try(FileChannel file=FileChannel.open(temp,StandardOpenOption.WRITE)) { file.force(true); }
        FilesEx.atomicMove(temp,target);
    }
    private static Map<String,Object> result(Plan plan,String status,long computed,long reused,long valid,long missing,List<Object> scenarios,List<Object> artifacts,long started,long prepared) {
        return map("schemaVersion",1,"status",status,"requestId",plan.fingerprint,"fingerprint",plan.fingerprint,"outputDirectory",plan.output.toString(),"effectiveOptions",plan.options,"scenarios",scenarios,"artifacts",artifacts,"computedBlocks",computed,"reusedBlocks",reused,"validCells",valid,"missingCells",missing,"readerAccess",READER_ACCESS,"timings",map("prepareMillis",millis(prepared-started),"totalMillis",millis(System.nanoTime()-started)));
    }
    private static Map<String,Object> cancel(Plan plan,Map<String,Object> state,long computed,long reused,long valid,long missing,List<Object> scenarios,long started,long prepared)throws IOException {
        state.put("status","cancelled");safeState(plan.output.resolve(STATE),state);
        Map<String,Object> result=result(plan,"cancelled",computed,reused,valid,missing,scenarios,new ArrayList<Object>(),started,prepared);
        safeState(plan.output.resolve(RESULT),result);return result;
    }
    private static void verifyInputs(Plan plan)throws IOException {
        for (Scenario scenario : plan.scenarios) {
            if (scenario.prepared != null) scenario.prepared.verifyCurrent();
            else for (ProjectionRaster raster : scenario.layers.values()) raster.verify();
            if (scenario.prior != null) scenario.prior.verify();
        }
        ModelBundle.open(plan.model.lambdas().getParent());
    }

    private static List<Object> export(Plan plan,Scenario scenario,Product product)throws IOException {
        String folder="scenarios/"+scenario.id+"/products/";Path target=inside(plan.output,folder+product.id+"."+product.format);Files.createDirectories(target.getParent());
        Path temp=Files.createTempFile(target.getParent(),".product-",".tmp"); Path headerTemp=null;
        List<Object> records=new ArrayList<Object>();GridDimension dim=scenario.dimension;int nodata=product.binary()?2:NODATA;
        try {
            if(product.format.equals("asc")) {
                try(BufferedWriter out=Files.newBufferedWriter(temp,StandardCharsets.US_ASCII)) {
                    out.write("ncols "+dim.ncols+"\nnrows "+dim.nrows+"\nxllcorner "+dim.xllcorner+"\nyllcorner "+dim.yllcorner+"\ncellsize "+dim.cellsize+"\nNODATA_value "+nodata+"\n");
                    for(int first=0,index=0;first<dim.nrows;index++) { int rows=Math.min(plan.blockRows,dim.nrows-first);try(DataInputStream chunk=chunkInput(plan,scenario,index,product)) { for(int row=0;row<rows;row++) { for(int col=0;col<dim.ncols;col++) { if(col>0)out.write(' ');out.write(product.binary()?Integer.toString(chunk.readUnsignedByte()):Float.toString(chunk.readFloat())); }out.write('\n'); } }first+=rows; }
                }
            } else if(product.format.equals("mxe")) {
                try(ObjectOutputStream out=new ObjectOutputStream(new GZIPOutputStream(Files.newOutputStream(temp)))) {
                    dim.write(out);out.writeInt(nodata);out.writeInt(product.binary()?Grid.BYTE:Grid.FLOAT);
                    for(int first=0,index=0;first<dim.nrows;index++){int rows=Math.min(plan.blockRows,dim.nrows-first);try(DataInputStream chunk=chunkInput(plan,scenario,index,product)){for(long i=0;i<(long)rows*dim.ncols;i++)if(product.binary())out.writeByte(chunk.readUnsignedByte());else out.writeFloat(chunk.readFloat());}first+=rows;}
                }
            } else {
                boolean bil=product.format.equals("bil");
                try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                    for(int first=0,index=0;first<dim.nrows;index++){int rows=Math.min(plan.blockRows,dim.nrows-first);try(DataInputStream chunk=chunkInput(plan,scenario,index,product)){for(long i=0;i<(long)rows*dim.ncols;i++){if(product.binary()){int value=chunk.readUnsignedByte();if(bil)out.writeByte(value);else out.writeShort(Short.reverseBytes((short)value));}else out.writeInt(Integer.reverseBytes(Float.floatToIntBits(chunk.readFloat())));}}first+=rows;}
                }
                headerTemp=Files.createTempFile(target.getParent(),".header-",".tmp");String header;
                if(bil) header="BYTEORDER I\nLAYOUT BIL\nNROWS "+dim.nrows+"\nNCOLS "+dim.ncols+"\nNBANDS 1\nNBITS "+(product.binary()?8:32)+"\n"+(product.binary()?"":"PIXELTYPE FLOAT\n")+"BANDROWBYTES "+((long)dim.ncols*(product.binary()?1:4))+"\nTOTALROWBYTES "+((long)dim.ncols*(product.binary()?1:4))+"\nBANDGAPBYTES 0\nNODATA "+nodata+"\nULXMAP "+(dim.xllcorner+dim.cellsize/2)+"\nULYMAP "+(dim.yllcorner+dim.cellsize*(dim.nrows-.5))+"\nXDIM "+dim.cellsize+"\nYDIM "+dim.cellsize+"\n";
                else header="[GeoReference]\nColumns="+dim.ncols+"\nRows="+dim.nrows+"\nMinX="+dim.xllcorner+"\nMinY="+dim.yllcorner+"\nMaxX="+(dim.xllcorner+dim.ncols*dim.cellsize)+"\nMaxY="+(dim.yllcorner+dim.nrows*dim.cellsize)+"\nResolutionX="+dim.cellsize+"\nResolutionY="+dim.cellsize+"\n[Data]\nDataType="+(product.binary()?"INT2S":"FLT4S")+"\nNoDataValue="+nodata+"\n[General]\nCreator=Maxent backend\nVersion="+Utils.getVersion()+"\nTitle="+product.id+"\n";
                Files.write(headerTemp,header.getBytes(StandardCharsets.US_ASCII));
                if(bil){commit(temp,target);records.add(record(plan.output,target));Path head=inside(plan.output,folder+product.id+".hdr");commit(headerTemp,head);records.add(record(plan.output,head));}
                else {Path data=inside(plan.output,folder+product.id+".gri");commit(temp,data);records.add(record(plan.output,data));commit(headerTemp,target);records.add(record(plan.output,target));}
            }
            if(product.format.equals("asc") || product.format.equals("mxe")){commit(temp,target);records.add(record(plan.output,target));}
            if(scenario.crs!=null){Path prj=inside(plan.output,folder+product.id+".prj");Path prjTemp=Files.createTempFile(target.getParent(),".crs-",".tmp");try{Files.write(prjTemp,(scenario.crs+"\n").getBytes(StandardCharsets.UTF_8));commit(prjTemp,prj);records.add(record(plan.output,prj));}finally{Files.deleteIfExists(prjTemp);}}
            for(Object record:records){Map<String,Object> r=Json.object(record);r.put("scenarioId",scenario.id);r.put("productId",product.id);r.put("kind",product.kind);r.put("format",product.format);}
            return records;
        } finally {Files.deleteIfExists(temp);if(headerTemp!=null)Files.deleteIfExists(headerTemp);}
    }
    private static DataInputStream chunkInput(Plan plan,Scenario scenario,int index,Product product)throws IOException { return new DataInputStream(new BufferedInputStream(Files.newInputStream(inside(plan.output,chunkPath(scenario,index,product))))); }

    /** Delete only manifest-owned intermediate chunks after validating completed final products. */
    public static Map<String,Object> cleanup(Path outputDirectory)throws IOException {
        Path output=outputDirectory.toAbsolutePath().normalize();noSymlinks(output);
        if(!Files.isRegularFile(output.resolve(REQUEST),LinkOption.NOFOLLOW_LINKS))throw new IOException("Not an owned projection directory");
        checkDirectory(output);
        try(Lock ignored=new Lock(output)) {
            Map<String,Object> request=FilesEx.readJson(output.resolve(REQUEST)),state=FilesEx.readJson(output.resolve(STATE)),result=FilesEx.readJson(output.resolve(RESULT));
            String fingerprint=string(request.get("fingerprint"),"fingerprint");
            Map<String,Object> identity=Json.object(request.get("identity"));
            if(!fingerprint.equals(FilesEx.sha256(Json.stringify(identity).getBytes(StandardCharsets.UTF_8)))||!fingerprint.equals(state.get("fingerprint"))||!fingerprint.equals(result.get("fingerprint"))||!"completed".equals(result.get("status"))||!finalArtifactsValid(output,identity,result.get("artifacts")))throw new IOException("Cleanup requires completed, verified projection products");
            long removed=0;Map<String,Object> blocks=Json.object(state.get("blocks"));
            for(Object value:blocks.values())for(Object file:(List<?>)Json.object(value).get("files")) {
                Map<String,Object> record=Json.object(file);String relative=string(record.get("relativePath"),"chunk relativePath");
                if(!relative.matches("scenarios/[A-Za-z0-9][A-Za-z0-9_-]{0,63}/chunks/[0-9]{8,10}/[A-Za-z0-9][A-Za-z0-9_-]{0,63}\\.chunk"))throw new IOException("Unsafe checkpoint cleanup path");
                Path chunk=inside(output,relative);if(Files.deleteIfExists(chunk))removed++;
            }
            blocks.clear();state.put("checkpointsCleaned",true);FilesEx.writeJson(output.resolve(STATE),state);
            return map("status","completed","requestId",fingerprint,"fingerprint",fingerprint,"removedChunkFiles",removed,"checkpointsCleaned",true);
        }
    }
}
