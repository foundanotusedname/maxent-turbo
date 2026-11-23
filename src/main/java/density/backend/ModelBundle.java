package density.backend;

import density.ModelInspector;
import density.Project;
import density.Utils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Portable, content-identified Maxent inference bundle. Opening always verifies content. */
public final class ModelBundle {
    private final Path directory;
    private final Map<String,Object> manifest;
    private ModelBundle(Path directory,Map<String,Object> manifest) { this.directory=directory; this.manifest=copy(manifest); }
    public Path lambdas() { return directory.resolve("model.lambdas"); }
    public Map<String,Object> manifest() { return copy(manifest); }
    private static Map<String,Object> copy(Map<String,Object> value) { return Json.object(Json.parse(Json.stringify(value))); }
    private static Map<String,Object> engine() {
        Map<String,Object> result=new LinkedHashMap<String,Object>(); result.put("name","Maxent"); result.put("version",Utils.getVersion()); return result;
    }
    public static ModelBundle importModel(Path lambdas,Path destination,Map<String,Object> defaults,Map<String,Object> metadata)throws IOException {
        Path source=lambdas.toAbsolutePath().normalize(), target=destination.toAbsolutePath().normalize();
        Map<String,Object> inspection=ModelInspector.inspect(source);
        Map<String,Object> prediction=validateDefaults(defaults==null ? Collections.<String,Object>emptyMap() : defaults);
        Path omission=source.resolveSibling(source.getFileName().toString().replaceFirst("\\.lambdas$", "")+"_omission.csv");
        boolean hasOmission=Files.isRegularFile(omission);
        if("cumulative".equals(prediction.get("outputformat")) && !hasOmission) throw new IOException("Cumulative output requires an omission table");
        if(hasOmission) validateOmission(omission);
        if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)) {
            if(Files.isSymbolicLink(target) || !Files.isDirectory(target)) throw new IOException("Bundle destination is not an owned empty directory");
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(target)) { if(entries.iterator().hasNext()) throw new IOException("Bundle destination must be new or empty: "+target); }
        } else Files.createDirectories(target);
        Files.copy(source,target.resolve("model.lambdas"));
        Map<String,Object> files=new LinkedHashMap<String,Object>(); files.put("model.lambdas",FilesEx.sha256(target.resolve("model.lambdas")));
        if(hasOmission) { Files.copy(omission,target.resolve("model_omission.csv")); files.put("model_omission.csv",FilesEx.sha256(target.resolve("model_omission.csv"))); }
        Map<String,Object> manifest=new LinkedHashMap<String,Object>();
        manifest.put("schemaVersion",1); manifest.put("engine",engine());
        manifest.putAll(inspection); manifest.put("predictionDefaults",prediction);
        manifest.put("thresholds",new ArrayList<Object>()); manifest.put("metadata",metadata==null ? new LinkedHashMap<String,Object>() : copy(metadata));
        manifest.put("files",files); manifest.put("modelId",identity(manifest));
        FilesEx.writeJson(target.resolve("model.json"),manifest);
        return open(target);
    }
    public static ModelBundle open(Path directory)throws IOException {
        Path root=directory.toAbsolutePath().normalize();
        if(Files.isSymbolicLink(root) || !Files.isDirectory(root)) throw new IOException("Missing or symlinked bundle directory: "+root);
        Path manifestFile=FilesEx.resolveInside(root,"model.json");
        if(Files.isSymbolicLink(manifestFile)) throw new IOException("Symlinked manifest");
        Map<String,Object> manifest=Json.read(manifestFile);
        if(!"1".equals(Json.stringify(manifest.get("schemaVersion")))) throw new IOException("Unsupported model schemaVersion");
        if(!identity(manifest).equals(manifest.get("modelId"))) throw new IOException("Model manifest identity mismatch");
        if(!Json.stringify(engine()).equals(Json.stringify(manifest.get("engine")))) throw new IOException("Unsupported model engine");
        Map<String,Object> files=Json.object(manifest.get("files"));
        if(!files.containsKey("model.lambdas")) throw new IOException("Bundle is missing model.lambdas");
        if(Files.exists(root.resolve("model_omission.csv"),LinkOption.NOFOLLOW_LINKS) && !files.containsKey("model_omission.csv"))
            throw new IOException("Undeclared cumulative table");
        for(Map.Entry<String,Object> entry:files.entrySet()) {
            Path file=FilesEx.resolveInside(root,entry.getKey());
            Path cursor=root;
            for(Path part:root.relativize(file)) { cursor=cursor.resolve(part); if(Files.isSymbolicLink(cursor)) throw new IOException("Symlinked bundle content: "+entry.getKey()); }
            if(!(entry.getValue() instanceof String) || !((String)entry.getValue()).matches("[0-9a-f]{64}") || !Files.isRegularFile(file) || !FilesEx.sha256(file).equals(entry.getValue()))
                throw new IOException("Model file checksum mismatch: "+entry.getKey());
        }
        Map<String,Object> prediction=validateDefaults(Json.object(manifest.get("predictionDefaults")));
        if(!Json.stringify(prediction).equals(Json.stringify(manifest.get("predictionDefaults")))) throw new IOException("Noncanonical prediction defaults");
        if("cumulative".equals(prediction.get("outputformat")) && !files.containsKey("model_omission.csv")) throw new IOException("Cumulative output requires an omission table");
        if(files.containsKey("model_omission.csv")) validateOmission(root.resolve("model_omission.csv"));
        Map<String,Object> inspection=ModelInspector.inspect(root.resolve("model.lambdas"));
        for(String key:inspection.keySet()) if(!Json.stringify(inspection.get(key)).equals(Json.stringify(manifest.get(key)))) throw new IOException("Model inspection differs from manifest: "+key);
        Json.object(manifest.get("metadata"));
        if(!(manifest.get("thresholds") instanceof List)) throw new IOException("Invalid model thresholds");
        return new ModelBundle(root,manifest);
    }
    private static String identity(Map<String,Object> manifest) {
        Map<String,Object> content=new LinkedHashMap<String,Object>(manifest); content.remove("modelId");
        return FilesEx.sha256(Json.stringify(content).getBytes(StandardCharsets.UTF_8));
    }
    /** Known inference options only; training and source diagnostics belong in metadata. */
    public static Map<String,Object> validateDefaults(Map<String,Object> defaults) {
        Map<String,Object> result=new LinkedHashMap<String,Object>(); result.put("outputformat","cloglog");
        Set<String> seen=new HashSet<String>();
        for(Map.Entry<String,Object> option:defaults.entrySet()) {
            String key=option.getKey().toLowerCase(Locale.ROOT); Object value=option.getValue();
            if(!seen.add(key)) throw new IllegalArgumentException("Duplicate prediction option: "+key);
            if(key.equals("outputformat") || key.equals("outputfiletype")) {
                if(!(value instanceof String)) throw new IllegalArgumentException("Expected string option: "+key);
                value=((String)value).toLowerCase(Locale.ROOT);
                List<String> allowed=key.equals("outputformat") ? Arrays.asList("raw","logistic","cloglog","cumulative") : Arrays.asList("asc","mxe","grd","bil");
                if(!allowed.contains(value)) throw new IllegalArgumentException("Invalid "+key+": "+value);
            } else if(key.equals("defaultprevalence")) {
                if(!(value instanceof Number)) throw new IllegalArgumentException("Expected numeric prevalence");
                double n=((Number)value).doubleValue(); if(!(n>0 && n<1)) throw new IllegalArgumentException("Prevalence must be between 0 and 1");
            } else if(Arrays.asList("doclamp","extrapolate","minclamping","fadebyclamping").contains(key)) {
                if(!(value instanceof Boolean)) throw new IllegalArgumentException("Expected boolean option: "+key);
            } else throw new IllegalArgumentException("Unknown prediction default: "+key);
            result.put(key,value);
        }
        return copy(result);
    }
    static void validateOmission(Path path)throws IOException {
        try {
            double[][] table=Project.readCumulativeIndex(path.toString());
            if(table[0].length==0 || table[0].length!=table[1].length) throw new IOException("Empty cumulative table");
            double raw=-1, cumulative=-1;
            for(int i=0;i<table[0].length;i++) {
                double x=table[0][i], y=table[1][i];
                if(Double.isNaN(x)||Double.isInfinite(x)||Double.isNaN(y)||Double.isInfinite(y)||x<0||x<raw||y<0||y>100||y<cumulative)
                    throw new IOException("Invalid cumulative table: "+path);
                raw=x; cumulative=y;
            }
        } catch(RuntimeException invalid) { throw new IOException("Invalid cumulative table: "+path,invalid); }
    }
}
