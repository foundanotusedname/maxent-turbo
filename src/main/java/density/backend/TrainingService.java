package density.backend;

import density.ArchiveTraining;
import density.BackendTraining;
import density.Params;
import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** Isolated legacy training with owned outputs and verified inference bundles. */
public final class TrainingService {
    private TrainingService() {}
    private static final Set<String> RESERVED=new HashSet<String>(Arrays.asList(
        "samplesfile","environmentallayers","outputdirectory","projectionlayers","outputgrids",
        "visible","autorun","askoverwrite","logfile","printversion","skipifexists","cache","appendtoresultsfile"));
    public static Map<String,Object> train(Map<String,Object> request)throws IOException,InterruptedException {
        return train(request, false);
    }

    public static Map<String,Object> trainArchive(Map<String,Object> request) throws IOException, InterruptedException {
        return train(request, true);
    }

    private static Map<String,Object> train(Map<String,Object> request, boolean archive)throws IOException,InterruptedException {
        Map<String,Object> safeRequest=Json.object(Json.parse(Json.stringify(request)));
        if (safeRequest.containsKey("progressSnapshots") && !(safeRequest.get("progressSnapshots") instanceof Boolean))
            throw new IllegalArgumentException("Expected boolean progressSnapshots");
        Path samples=path(safeRequest,"samples"), environment=path(safeRequest,"environment"), output=path(safeRequest,"outputDirectory");
        if(!Files.isRegularFile(samples) || (!Files.isDirectory(environment) && !Files.isRegularFile(environment))) throw new IOException("Missing training inputs");
        if(samples.startsWith(output) || environment.startsWith(output) || (Files.isDirectory(environment) && output.startsWith(environment)))
            throw new IllegalArgumentException("Training output must be separate from inputs");
        Map<String,Object> requested=safeRequest.containsKey("options") ? Json.object(safeRequest.get("options")) : Collections.<String,Object>emptyMap();
        Map<String,Object> options=validateOptions(requested);
        if (archive) {
            for (String diagnostic : Arrays.asList("responsecurves", "jackknife", "plots", "writeplotdata")) options.put(diagnostic, true);
            options.putIfAbsent("pictures", true);
            options.put("outputfiletype", "mxe");
            options.put("perspeciesresults", false);
        } else {
            for (String diagnostic : Arrays.asList("responsecurves", "pictures", "jackknife")) options.putIfAbsent(diagnostic, false);
        }
        options.put("samplesfile",samples.toString()); options.put("environmentallayers",environment.toString());
        Path raw=output.resolve("training"); options.put("outputdirectory",raw.toString());
        options.put("outputgrids",archive); options.put("projectionlayers",""); options.put("visible",false); options.put("autorun",true);
        options.put("askoverwrite",false); options.put("skipifexists",false); options.put("appendtoresultsfile",false); options.put("cache",false);
        options.put("logfile","maxent.log");
        Map<String,Object> inputs=new LinkedHashMap<String,Object>();
        inputs.put("samples",inputIdentity(samples)); inputs.put("environment",inputIdentity(environment));
        for(String key:Arrays.asList("biasfile","testsamplesfile","factorbiasout","priordistribution","debiasaverages")) {
            if(options.containsKey(key) && !options.get(key).toString().isEmpty()) {
                Path extra=Paths.get(options.get(key).toString()).toAbsolutePath().normalize();
                inputs.put(key,inputIdentity(extra)); options.put(key,extra.toString());
            }
        }
        Files.createDirectories(output);
        // This service can coexist with JobService's state, but never reuses another trainer's outputs.
        Set<String> jobFiles=new HashSet<String>(Arrays.asList("request.json","status.json","result.json",".job.lock","CANCEL","stdout.log","stderr.log"));
        if(Files.isSymbolicLink(output)) throw new IOException("Symlinked training output");
        try(DirectoryStream<Path> entries=Files.newDirectoryStream(output)) {
            for(Path entry:entries) if(!jobFiles.contains(entry.getFileName().toString()) || Files.isSymbolicLink(entry) || !Files.isRegularFile(entry))
                throw new IOException("Training output already has an owner: "+output);
        }
        Files.createDirectory(raw);
        FilesEx.writeJson(output.resolve("training-request.json"),safeRequest);
        Path progressFile = Boolean.TRUE.equals(safeRequest.get("progressSnapshots"))
                ? output.resolve("training-progress.json") : null;
        Path portableJar=JobService.portableClasspathJar();
        List<String> command=new ArrayList<String>();
        String javaName=System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java";
        command.add(Paths.get(System.getProperty("java.home"),"bin",javaName).toString());
        command.add("-Xms16m"); command.add("-Xmx"+Runtime.getRuntime().maxMemory());
        command.add("-Djava.awt.headless=true");
        command.add(JvmArguments.JVM_OPTION);
        String encodedProgress = progressFile == null ? null
                : "-D" + TrainingProgress.FILE_PROPERTY + "=" + JvmArguments.encode(progressFile.toString());
        if (encodedProgress != null) command.add(encodedProgress);
        if (archive) command.add("-Dfile.encoding=UTF-8");
        command.add("-cp"); command.add(portableJar==null ? JobService.absoluteClasspath() : portableJar.getFileName().toString());
        command.add(archive ? ArchiveTraining.class.getName() : BackendTraining.class.getName());
        List<String> keys=new ArrayList<String>(options.keySet()); Collections.sort(keys);
        List<String> trainingArguments = new ArrayList<>();
        for(String key:keys) {
            Object value=options.get(key);
            if(value instanceof List) for(Object item:(List<?>)value) trainingArguments.add(key+"="+item);
            else trainingArguments.add(key+"="+value);
        }
        List<String> readableCommand = new ArrayList<>(command);
        readableCommand.remove(JvmArguments.JVM_OPTION);
        if (encodedProgress != null)
            readableCommand.set(readableCommand.indexOf(encodedProgress),
                    "-D" + TrainingProgress.FILE_PROPERTY + "=" + progressFile);
        readableCommand.addAll(trainingArguments);
        for(String argument:trainingArguments) command.add(JvmArguments.encode(argument));
        Map<String,Object> provenance=new LinkedHashMap<String,Object>();
        provenance.put("schemaVersion",1); provenance.put("request",safeRequest); provenance.put("inputs",inputs); provenance.put("options",options);
        provenance.put("command",readableCommand); provenance.put("launchCommand",command);
        provenance.put("startedAtMillis",System.currentTimeMillis());
        provenance.put("stdout","training-stdout.log"); provenance.put("stderr","training-stderr.log"); provenance.put("status","running");
        FilesEx.writeJson(output.resolve("training.json"),provenance);
        Map<String,Object> result=new LinkedHashMap<String,Object>(); result.put("outputDirectory",output.toString());
        Process process=null;
        try {
            if(Files.exists(output.resolve("CANCEL"))) throw new CancellationException("Training cancelled");
            TrainingProgress.stage(progressFile, "Starting MaxEnt training");
            ProcessBuilder builder=new ProcessBuilder(command);
            builder.directory(portableJar==null ? raw.toFile() : portableJar.getParent().toFile());
            builder.redirectOutput(output.resolve("training-stdout.log").toFile()); builder.redirectError(output.resolve("training-stderr.log").toFile());
            process=builder.start();
            while(!process.waitFor(200,TimeUnit.MILLISECONDS)) {
                if(Files.exists(output.resolve("CANCEL"))) throw new CancellationException("Training cancelled");
            }
            int exit=process.exitValue(); provenance.put("exitCode",exit);
            if(exit!=0) throw new IOException("Maxent training exited with code "+exit+"; see training-stderr.log");
            if (!Files.isRegularFile(raw.resolve(BackendTraining.COMPLETION_FILE)))
                throw new IOException("Maxent did not complete all training steps; see training-stderr.log");
            List<Path> lambdas=new ArrayList<Path>();
            try(DirectoryStream<Path> files=Files.newDirectoryStream(raw,"*.lambdas")) { for(Path file:files) lambdas.add(file); }
            Collections.sort(lambdas);
            if(lambdas.isEmpty()) throw new IOException("Maxent produced no model files; see training logs");
            Map<String,Object> defaults=new LinkedHashMap<String,Object>();
            for(String key:Arrays.asList("outputformat","doclamp","extrapolate","minclamping","fadebyclamping","defaultprevalence")) if(options.containsKey(key)) defaults.put(key,options.get(key));
            if (archive) {
                TrainingProgress.stage(progressFile, "Archiving trained models");
                archiveModels(raw, output, lambdas, defaults, provenance, result);
            } else {
                // Validate every candidate before exporting any bundle; exit 0 alone is insufficient.
                for(Path file:lambdas) density.ModelInspector.inspect(file);
                Files.createDirectory(output.resolve("models"));
                List<Object> models=new ArrayList<Object>();
                for(Path file:lambdas) {
                    String name=file.getFileName().toString().replaceFirst("\\.lambdas$", "");
                    Path destination=FilesEx.resolveInside(output,"models/"+name);
                    Map<String,Object> metadata=new LinkedHashMap<String,Object>(); metadata.put("speciesOrReplicate",name); metadata.put("trainingOptions",options);
                    ModelBundle bundle=ModelBundle.importModel(file,destination,defaults,metadata);
                    Map<String,Object> model=new LinkedHashMap<String,Object>(); model.put("id",name); model.put("directory",destination.toString()); model.put("modelId",bundle.manifest().get("modelId")); models.add(model);
                }
                result.put("models",models);
            }
            result.put("status","completed"); provenance.put("status","completed");
            return result;
        } catch(IOException | InterruptedException | RuntimeException error) {
            if(process!=null && process.isAlive()) {
                process.destroy();
                if(!process.waitFor(2,TimeUnit.SECONDS)) process.destroyForcibly();
            }
            String status=error instanceof CancellationException || error instanceof InterruptedException ? "cancelled" : "failed";
            provenance.put("status",status); provenance.put("error",error.toString());
            result.put("status",status); result.put("error",error.toString());
            throw error;
        } finally {
            provenance.put("finishedAtMillis",System.currentTimeMillis());
            if(process!=null && !process.isAlive()) provenance.put("exitCode",process.exitValue());
            FilesEx.writeJson(output.resolve("training.json"),provenance);
            FilesEx.writeJson(output.resolve("training-result.json"),result);
        }
    }

    private static void archiveModels(Path raw, Path output, List<Path> lambdas, Map<String,Object> defaults,
                                      Map<String,Object> provenance, Map<String,Object> result) throws IOException {
        Map<String,Object> observations = Json.read(raw.resolve(ArchiveTraining.OBSERVATIONS));
        Map<String,Object> groups = Json.object(observations.get("groups"));
        Set<String> weights = new HashSet<String>();
        for (Path file : lambdas) weights.add(file.getFileName().toString().replaceFirst("\\.lambdas$", ""));
        Map<String,Object> training = JobStore.copy(provenance);
        training.put("status", "completed");
        training.put("finishedAtMillis", System.currentTimeMillis());
        List<String> archivedSpecies = new ArrayList<String>();
        List<String> skippedSpecies = new ArrayList<String>();
        Path temporary = Files.createTempDirectory(output, ".model-archive-run-");
        Path destination = output.resolve("models");
        boolean published = false;
        try {
            for (Map.Entry<String,Object> group : groups.entrySet()) {
                String species = group.getKey();
                List<String> names = new ArrayList<String>();
                for (Object member : (List<?>) group.getValue()) names.add((String) member);
                if (Collections.disjoint(weights, names)) {
                    skippedSpecies.add(species);
                    continue;
                }
                if (!weights.containsAll(names)) throw new IOException("Training produced incomplete replicates for " + species);
                if (Files.exists(output.resolve("CANCEL"))) throw new CancellationException("Training cancelled");
                ModelArchive.seal(raw, FilesEx.resolveInside(temporary, species), species, names, groups.keySet(), defaults, training, observations);
                archivedSpecies.add(species);
                weights.removeAll(names);
            }
            if (archivedSpecies.isEmpty() || !weights.isEmpty()) throw new IOException("Training outputs do not match the archived species");
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
            published = true;
        } finally {
            if (!published) ModelArchive.removeTemporaryDirectory(temporary);
        }
        List<Object> models = new ArrayList<Object>();
        List<Object> artifacts = new ArrayList<Object>();
        for (String name : archivedSpecies) {
            ModelArchive archive = ModelArchive.open(destination.resolve(name));
            models.add(archive.description());
            artifacts.addAll(archive.artifacts());
        }
        result.put("models", models);
        result.put("artifacts", artifacts);
        result.put("skippedSpecies", skippedSpecies);
    }
    private static Path path(Map<String,Object> request,String key) {
        Object value=request.get(key);
        if(!(value instanceof String) || ((String)value).trim().isEmpty()) throw new IllegalArgumentException("Missing path: "+key);
        return Paths.get((String)value).toAbsolutePath().normalize();
    }
    private static Map<String,Object> validateOptions(Map<String,Object> input) {
        Params params=new Params(); Set<String> known=new HashSet<String>(Arrays.asList(params.getParameters()));
        known.add("setfeaturebeta");
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        for(Map.Entry<String,Object> entry:input.entrySet()) {
            String key=entry.getKey().toLowerCase(Locale.ROOT);
            if(!known.contains(key) || RESERVED.contains(key) || result.containsKey(key)) throw new IllegalArgumentException("Unknown, duplicate or reserved training option: "+key);
            Object value=entry.getValue();
            if (key.equals("setfeaturebeta")) {
                List<?> settings = value instanceof List ? (List<?>) value : Collections.singletonList(value);
                if (settings.isEmpty()) throw new IllegalArgumentException("Empty setfeaturebeta list");
                for (Object setting : settings) verifyFeatureBeta(setting);
                result.put(key,value);
                continue;
            }
            String type=params.getType(key);
            if(type.equals("int") && value instanceof Number) {
                double n=((Number)value).doubleValue();
                if(n<Integer.MIN_VALUE || n>Integer.MAX_VALUE || n!=Math.rint(n)) throw new IllegalArgumentException("Invalid integer: "+key);
                value=((Number)value).intValue();
            }
            List<?> values=value instanceof List ? (List<?>)value : Collections.singletonList(value);
            if(value instanceof List && !key.startsWith("toggle")) throw new IllegalArgumentException("Lists only apply to toggle options");
            for(Object item:values) {
                if(!(item instanceof String || item instanceof Number || item instanceof Boolean)) throw new IllegalArgumentException("Invalid training option: "+key);
                if(type.equals("boolean") && !(item instanceof Boolean)) throw new IllegalArgumentException("Expected boolean: "+key);
                if((type.equals("int") || type.equals("double")) && !(item instanceof Number)) throw new IllegalArgumentException("Expected number: "+key);
                if(item instanceof Number) { double n=((Number)item).doubleValue(); if(Double.isInfinite(n)||Double.isNaN(n)||(type.equals("int")&&n!=Math.rint(n))) throw new IllegalArgumentException("Invalid number: "+key); }
                if(!params.parseParam(key+"="+item)) throw new IllegalArgumentException("Invalid training option value: "+key);
            }
            result.put(key,value);
        }
        return result;
    }
    private static void verifyFeatureBeta(Object setting) {
        if (!(setting instanceof String)) throw new IllegalArgumentException("setfeaturebeta requires feature:number");
        String[] parts = ((String) setting).split(":", -1);
        if (parts.length != 2 || parts[0].isEmpty() || !Double.isFinite(Double.parseDouble(parts[1])))
            throw new IllegalArgumentException("Invalid setfeaturebeta: " + setting);
    }

    public static Map<String,Object> inputIdentity(Path source)throws IOException {
        Path path=source.toAbsolutePath().normalize();
        Map<String,Object> result=new LinkedHashMap<String,Object>(); result.put("path",path.toString());
        Map<String,Object> hashes=new TreeMap<String,Object>();
        if(Files.isDirectory(path)) {
            try(Stream<Path> stream=Files.walk(path)) {
                Iterator<Path> files=stream.iterator();
                while(files.hasNext()) { Path file=files.next(); if(Files.isRegularFile(file)) hashes.put(path.relativize(file).toString().replace(File.separatorChar,'/'),FilesEx.sha256(file)); }
            }
            if(hashes.isEmpty()) throw new IOException("Empty training input directory: "+path);
        } else {
            for (Path related : BackendTraining.inputFiles(path)) {
                if (!Files.isRegularFile(related)) throw new IOException("Missing training input: " + related);
                hashes.put(related.getFileName().toString(),FilesEx.sha256(related));
            }
        }
        result.put("files",hashes); return result;
    }
}
