package density.backend;

import java.io.File;
import java.io.IOException;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** On-disk ownership, immutable requests and artifact verification for one job. */
final class JobStore {
    final Path directory;
    JobStore(Path directory) throws IOException {
        this.directory=directory.toAbsolutePath().normalize();
        for(Path p=this.directory;p!=null;p=p.getParent())
            if(Files.isSymbolicLink(p)) throw new IOException("Symlinked job path: "+p);
    }
    static Map<String,Object> map(Object... pairs) {
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        for(int i=0;i<pairs.length;i+=2) result.put((String)pairs[i],pairs[i+1]);
        return result;
    }
    static Map<String,Object> copy(Map<String,Object> value) { return Json.object(Json.parse(Json.stringify(value))); }
    static Path path(Map<String,Object> value,String key) {
        Object text=value.get(key);
        if(!(text instanceof String) || ((String)text).trim().isEmpty()) throw new IllegalArgumentException("Missing path: "+key);
        Path result=Paths.get((String)text);
        if(!result.isAbsolute()) throw new IllegalArgumentException("Expected absolute path: "+key);
        return result.toAbsolutePath().normalize();
    }
    static String identity(String kind,Map<String,Object> request) {
        return FilesEx.sha256(Json.stringify(map("kind",kind,"request",request)).getBytes(StandardCharsets.UTF_8));
    }
    static List<Path> inputs(String kind,Map<String,Object> request) {
        List<Path> inputs=new ArrayList<Path>();
        if("train".equals(kind) || "train-archive".equals(kind)) {
            inputs.add(path(request,"samples")); inputs.add(path(request,"environment"));
            if(request.containsKey("options")) for(Map.Entry<String,Object> option:Json.object(request.get("options")).entrySet()) {
                String key=option.getKey().toLowerCase(Locale.ROOT);
                if(Arrays.asList("biasfile","testsamplesfile","factorbiasout","priordistribution","debiasaverages").contains(key) && !String.valueOf(option.getValue()).isEmpty())
                    inputs.add(path(map(key,option.getValue()),key));
            }
        } else if("project".equals(kind)) {
            inputs.add(path(request,"model")); Object scenarios=request.get("scenarios");
            if(!(scenarios instanceof List)) throw new IllegalArgumentException("Expected scenarios array");
            for (Object value : (List<?>) scenarios) {
                Map<String,Object> scenario = Json.object(value);
                if (scenario.containsKey("preparedInputs")) {
                    if (scenario.containsKey("layers")) throw new IllegalArgumentException("Specify either layers or preparedInputs");
                    inputs.add(path(scenario, "preparedInputs"));
                } else {
                    Map<String,Object> layers = Json.object(scenario.get("layers"));
                    for (String layer : layers.keySet()) inputs.add(path(layers, layer));
                }
                if (scenario.containsKey("prior")) inputs.add(path(scenario, "prior"));
            }
        } else if("matrix-project".equals(kind)) {
            if(request.containsKey("sourceSealDirectory")) inputs.add(path(request,"sourceSealDirectory"));
            for(Object value : MatrixRequest.list(request,"models")) inputs.add(path(Json.object(value),"package"));
            for(Object value : MatrixRequest.list(request,"scenarios")) {
                Map<String,Object> scenario=Json.object(value), layers=Json.object(scenario.get("layers"));
                for(String name : layers.keySet()) inputs.add(path(layers,name));
                if(scenario.containsKey("prior")) inputs.add(path(scenario,"prior"));
            }
        }
        return inputs;
    }
    static void separate(Path output,List<Path> inputs) {
        for(Path input:inputs) if(input.startsWith(output) || (Files.isDirectory(input) && output.startsWith(input)))
            throw new IllegalArgumentException("Output must be separate from model and data inputs: "+output+" / "+input);
    }
    Lock lock(boolean create) throws IOException {
        if(create) Files.createDirectories(directory);
        if(!Files.isDirectory(directory)) throw new IllegalArgumentException("Missing job directory: "+directory);
        Path file=directory.resolve(".job.lock");
        if(Files.isSymbolicLink(file)) throw new IOException("Symlinked job lock");
        FileChannel channel=FileChannel.open(file,StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        try {
            FileLock lock;
            try { lock=channel.tryLock(); } catch(OverlappingFileLockException busy) { lock=null; }
            if(lock==null) throw new IllegalArgumentException("Job is already active: "+directory);
            return new Lock(channel,lock);
        } catch(IOException | RuntimeException error) { channel.close(); throw error; }
    }
    static final class Lock implements AutoCloseable {
        final FileChannel channel; final FileLock lock;
        Lock(FileChannel channel,FileLock lock) { this.channel=channel; this.lock=lock; }
        public void close() throws IOException { try { lock.release(); } finally { channel.close(); } }
    }
    boolean active() throws IOException {
        try(Lock ignored=lock(false)) { return false; }
        catch(IllegalArgumentException busy) { return true; }
    }
    Map<String,Object> request() throws IOException {
        Path file=directory.resolve("request.json");
        if(!Files.isRegularFile(file) || Files.isSymbolicLink(file)) throw new IllegalArgumentException("Not a backend job: "+directory);
        Map<String,Object> wrapper=Json.read(file);
        if(!"1".equals(Json.stringify(wrapper.get("schemaVersion")))) throw new IOException("Unsupported job schemaVersion");
        String kind=JobService.kind(wrapper.get("kind")); Map<String,Object> request=Json.object(wrapper.get("request"));
        if(!directory.equals(path(request,"outputDirectory")) || !identity(kind,request).equals(wrapper.get("requestId")))
            throw new IOException("Job request identity mismatch");
        return wrapper;
    }
    Map<String,Object> claim(String kind,Map<String,Object> request) throws IOException {
        String id=identity(kind,request);
        if(Files.exists(directory.resolve("request.json"),LinkOption.NOFOLLOW_LINKS)) {
            Map<String,Object> wrapper=request();
            if(!id.equals(wrapper.get("requestId"))) throw new IllegalArgumentException("Different request already owns job directory: "+directory);
            return wrapper;
        }
        try(DirectoryStream<Path> entries=Files.newDirectoryStream(directory)) {
            for(Path entry:entries) if(!entry.getFileName().toString().equals(".job.lock"))
                throw new IllegalArgumentException("Job output must be new or empty: "+directory);
        }
        Map<String,Object> wrapper=map("schemaVersion",1,"kind",kind,"request",request,"requestId",id,"createdAtMillis",System.currentTimeMillis());
        FilesEx.writeJson(directory.resolve("request.json"),wrapper); return wrapper;
    }
    Map<String,Object> state() throws IOException {
        Path file=directory.resolve("status.json");
        return Files.exists(file) ? Json.read(file) : map("status","queued");
    }
    void state(Map<String,Object> state) throws IOException { FilesEx.writeJson(directory.resolve("status.json"),state); }
    Map<String,Object> decorate(Map<String,Object> result,Map<String,Object> wrapper) {
        Map<String,Object> decorated=copy(result); Object engineId=decorated.get("requestId");
        if(engineId!=null && !engineId.equals(wrapper.get("requestId"))) decorated.put("engineRequestId",engineId);
        decorated.put("jobDirectory",directory.toString()); decorated.put("requestId",wrapper.get("requestId"));
        decorated.put("kind",wrapper.get("kind")); return decorated;
    }
    static boolean terminal(String status) { return Arrays.asList("completed","failed","cancelled").contains(status); }
    void verifyArtifacts(Map<String,Object> result) throws IOException {
        verifyArtifacts(result,true);
    }
    void verifyArtifacts(Map<String,Object> result,boolean checkDigest) throws IOException {
        Object list=result.get("artifacts");
        if(!(list instanceof List)) throw new IOException("Missing artifact inventory");
        Set<Path> speciesProducts=null;
        if("matrix-project".equals(result.get("kind"))) {
            Map<String,Object> request=Json.object(request().get("request"));
            if(MatrixRequest.speciesFirst(request)) speciesProducts=MatrixOutput.speciesArtifacts(directory,request);
        }
        Set<Path> seen=new HashSet<Path>();
        for(Object item:(List<?>)list) {
            Map<String,Object> artifact=Json.object(item); Path file=path(artifact,"path");
            if(speciesProducts!=null) {
                if(!speciesProducts.remove(file)) throw new IOException("Unexpected species-first matrix artifact: "+file);
                if(Files.isSymbolicLink(file)) throw new IOException("Symlinked artifact: "+file);
            } else {
                if(!file.startsWith(directory) || file.equals(directory)) throw new IOException("Artifact outside job directory: "+file);
                Path owned=FilesEx.resolveInside(directory,directory.relativize(file).toString().replace(File.separatorChar,'/'));
                for(Path p=owned;!p.equals(directory);p=p.getParent()) if(Files.isSymbolicLink(p)) throw new IOException("Symlinked artifact: "+file);
            }
            Object bytes=artifact.get("bytes"),hash=artifact.get("sha256");
            if(!seen.add(file) || !(bytes instanceof Number) || !(hash instanceof String) || !((String)hash).matches("[0-9a-f]{64}") ||
                !Files.isRegularFile(file) || !Json.stringify(bytes).equals(Json.stringify(Files.size(file))) || (checkDigest && !FilesEx.sha256(file).equals(hash)))
                throw new IOException("Artifact checksum/length mismatch: "+file);
        }
        if(speciesProducts!=null && !speciesProducts.isEmpty()) throw new IOException("Missing species-first matrix artifacts: "+speciesProducts);
    }
    static Map<String,Object> artifact(Path path) throws IOException {
        return map("path",path.toAbsolutePath().normalize().toString(),"bytes",Files.size(path),"sha256",FilesEx.sha256(path));
    }
}
