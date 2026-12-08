package density.backend;

import density.ArchiveTraining;
import density.BackendTraining;
import density.Params;
import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

/** Isolated legacy training with owned outputs and verified inference bundles. */
public final class TrainingService {
    private TrainingService() {}
    private static final Set<String> RESERVED=new HashSet<String>(Arrays.asList(
        "samplesfile","environmentallayers","outputdirectory","projectionlayers",
        "visible","autorun","askoverwrite","logfile","printversion","skipifexists","cache","appendtoresultsfile"));
    public static Map<String,Object> train(Map<String,Object> request)throws IOException,InterruptedException {
        return train(request, false, null, null);
    }

    public static Map<String,Object> trainArchive(Map<String,Object> request) throws IOException, InterruptedException {
        return train(request, true, null, null);
    }

    static Map<String,Object> train(Map<String,Object> request, Map<String,Object> precomputedInputs)
            throws IOException, InterruptedException {
        return train(request, false, precomputedInputs, null);
    }

    static Map<String,Object> train(Map<String,Object> request, Map<String,Object> precomputedInputs,
            CancellationMonitor parentCancel) throws IOException, InterruptedException {
        return train(request, false, precomputedInputs, parentCancel);
    }

    static Map<String,Object> trainArchive(Map<String,Object> request, Map<String,Object> precomputedInputs)
            throws IOException, InterruptedException {
        return train(request, true, precomputedInputs, null);
    }

    static Map<String,Object> trainArchive(Map<String,Object> request, Map<String,Object> precomputedInputs,
            CancellationMonitor parentCancel) throws IOException, InterruptedException {
        return train(request, true, precomputedInputs, parentCancel);
    }

    private static Map<String,Object> train(Map<String,Object> request, boolean archive,
            Map<String,Object> precomputedInputs, CancellationMonitor parentCancel) throws IOException, InterruptedException {
        Map<String,Object> safeRequest=Json.object(Json.parse(Json.stringify(request)));
        if (safeRequest.containsKey("progressSnapshots") && !(safeRequest.get("progressSnapshots") instanceof Boolean))
            throw new IllegalArgumentException("Expected boolean progressSnapshots");
        if (safeRequest.containsKey("skipInputAudit") && !(safeRequest.get("skipInputAudit") instanceof Boolean))
            throw new IllegalArgumentException("Expected boolean skipInputAudit");
        boolean skipAudit = Boolean.TRUE.equals(safeRequest.get("skipInputAudit"));
        Path samples=path(safeRequest,"samples"), environment=path(safeRequest,"environment"), output=path(safeRequest,"outputDirectory");
        if(!Files.isRegularFile(samples) || (!Files.isDirectory(environment) && !Files.isRegularFile(environment))) throw new IOException("Missing training inputs");
        if(samples.startsWith(output) || environment.startsWith(output) || (Files.isDirectory(environment) && output.startsWith(environment)))
            throw new IllegalArgumentException("Training output must be separate from inputs");
        Map<String,Object> requested=safeRequest.containsKey("options") ? Json.object(safeRequest.get("options")) : Collections.<String,Object>emptyMap();
        Map<String,Object> options=validateOptions(requested);
        int threads = options.get("threads") instanceof Number ? Math.max(1, ((Number) options.get("threads")).intValue()) : 1;
        if (archive) {
            for (String diagnostic : Arrays.asList("responsecurves", "jackknife", "plots", "writeplotdata")) options.putIfAbsent(diagnostic, true);
            options.putIfAbsent("pictures", false);
            options.put("perspeciesresults", false);
        } else {
            for (String diagnostic : Arrays.asList("responsecurves", "pictures", "jackknife")) options.putIfAbsent(diagnostic, false);
        }
        options.put("samplesfile",samples.toString()); options.put("environmentallayers",environment.toString());
        Path raw=output.resolve("training"); options.put("outputdirectory",raw.toString());
        options.putIfAbsent("outputgrids",false); options.put("projectionlayers",""); options.put("visible",false); options.put("autorun",true);
        options.put("askoverwrite",false); options.put("skipifexists",false); options.put("appendtoresultsfile",false); options.put("cache",false);
        options.put("logfile","maxent.log");
        Files.createDirectories(output);
        // This service can coexist with JobService's state, but never reuses another trainer's outputs.
        Set<String> jobFiles=new HashSet<String>(Arrays.asList("request.json","status.json","result.json",".job.lock","CANCEL","stdout.log","stderr.log"));
        if(Files.isSymbolicLink(output)) throw new IOException("Symlinked training output");
        try(DirectoryStream<Path> entries=Files.newDirectoryStream(output)) {
            for(Path entry:entries) if(!jobFiles.contains(entry.getFileName().toString()) || Files.isSymbolicLink(entry) || !Files.isRegularFile(entry))
                throw new IOException("Training output already has an owner: "+output);
        }
        try (CancellationMonitor cancel = CancellationMonitor.forDirectory(output, parentCancel)) {
        Map<String,Object> inputs;
        try {
            cancel.check("Training");
            if (precomputedInputs != null) {
                inputs = precomputedInputs;
                for(String key:Arrays.asList("biasfile","testsamplesfile","factorbiasout","priordistribution","debiasaverages")) {
                    if(options.containsKey(key) && !options.get(key).toString().isEmpty()) {
                        Path extra=Paths.get(options.get(key).toString()).toAbsolutePath().normalize();
                        options.put(key,extra.toString());
                    }
                }
            } else {
                inputs=new LinkedHashMap<String,Object>();
                inputs.put("samples",inputIdentity(samples, !skipAudit, threads, null, cancel));
                inputs.put("environment",inputIdentity(environment, !skipAudit, threads, null, cancel));
                for(String key:Arrays.asList("biasfile","testsamplesfile","factorbiasout","priordistribution","debiasaverages")) {
                    if(options.containsKey(key) && !options.get(key).toString().isEmpty()) {
                        Path extra=Paths.get(options.get(key).toString()).toAbsolutePath().normalize();
                        inputs.put(key,inputIdentity(extra, !skipAudit, threads, null, cancel));
                        options.put(key,extra.toString());
                    }
                }
            }
        } catch (CancellationException cancelledEarly) {
            Map<String,Object> cancelledResult = new LinkedHashMap<String,Object>();
            cancelledResult.put("outputDirectory", output.toString());
            cancelledResult.put("status", "cancelled");
            cancelledResult.put("error", cancelledEarly.toString());
            FilesEx.writeJson(output.resolve("training-result.json"), cancelledResult);
            throw cancelledEarly;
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
            cancel.check("Training");
            TrainingProgress.stage(progressFile, "Starting MaxEnt training");
            ProcessBuilder builder=new ProcessBuilder(command);
            builder.directory(portableJar==null ? raw.toFile() : portableJar.getParent().toFile());
            builder.redirectOutput(output.resolve("training-stdout.log").toFile()); builder.redirectError(output.resolve("training-stderr.log").toFile());
            process=builder.start();
            while(!process.waitFor(200,TimeUnit.MILLISECONDS)) {
                cancel.check("Training");
            }
            cancel.check("Training");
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
                archiveModels(raw, output, lambdas, defaults, provenance, result, threads, progressFile, cancel);
            } else {
                // Validate every candidate before exporting any bundle; exit 0 alone is insufficient.
                for(Path file:lambdas) { cancel.check("Training bundle export"); density.ModelInspector.inspect(file); }
                Files.createDirectory(output.resolve("models"));
                List<Object> models=new ArrayList<Object>();
                List<Object> artifacts=new ArrayList<Object>();
                for(Path file:lambdas) {
                    cancel.check("Training bundle export");
                    String name=file.getFileName().toString().replaceFirst("\\.lambdas$", "");
                    Path destination=FilesEx.resolveInside(output,"models/"+name);
                    Map<String,Object> metadata=new LinkedHashMap<String,Object>(); metadata.put("speciesOrReplicate",name); metadata.put("trainingOptions",options);
                    ModelBundle bundle=ModelBundle.importModel(file,destination,defaults,metadata);
                    Map<String,Object> model=new LinkedHashMap<String,Object>(); model.put("id",name); model.put("directory",destination.toString()); model.put("modelId",bundle.manifest().get("modelId")); models.add(model);
                    artifacts.addAll(ModelArchive.open(destination).coreArtifacts());
                }
                result.put("models",models);
                result.put("artifacts",artifacts);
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
    }

    static void archiveModels(Path raw, Path output, List<Path> lambdas, Map<String,Object> defaults,
                              Map<String,Object> provenance, Map<String,Object> result, int threads,
                              Path progressFile, CancellationMonitor cancel) throws IOException {
        CancellationMonitor monitor = cancel != null ? cancel : CancellationMonitor.none();
        monitor.check("Model archiving");
        Map<String,Object> observations = Json.read(raw.resolve(ArchiveTraining.OBSERVATIONS));
        Map<String,Object> groups = Json.object(observations.get("groups"));
        Set<String> weights = new HashSet<String>();
        for (Path file : lambdas) weights.add(file.getFileName().toString().replaceFirst("\\.lambdas$", ""));
        Map<String,Object> training = JobStore.copy(provenance);
        training.put("status", "completed");
        training.put("finishedAtMillis", System.currentTimeMillis());
        List<String> archivedSpecies = new ArrayList<String>();
        List<String> skippedSpecies = new ArrayList<String>();
        Map<String,List<String>> toSeal = new LinkedHashMap<String,List<String>>();
        for (Map.Entry<String,Object> group : groups.entrySet()) {
            String species = group.getKey();
            List<String> names = new ArrayList<String>();
            for (Object member : (List<?>) group.getValue()) names.add((String) member);
            if (Collections.disjoint(weights, names)) {
                skippedSpecies.add(species);
                continue;
            }
            if (!weights.containsAll(names)) throw new IOException("Training produced incomplete replicates for " + species);
            toSeal.put(species, names);
            archivedSpecies.add(species);
            weights.removeAll(names);
        }
        if (archivedSpecies.isEmpty() || !weights.isEmpty()) throw new IOException("Training outputs do not match the archived species");
        Path temporary = Files.createTempDirectory(output, ".model-archive-run-");
        Path destination = output.resolve("models");
        boolean published = false;
        final int total = toSeal.size();
        final long archiveStart = System.nanoTime();
        final long[] lastReport = {0L};
        reportStageProgress(progressFile, "Archiving models", 0, total, archiveStart, lastReport);
        try {
            final Map<String,List<String>> diagnosticsBySpecies = ModelArchive.partitionDiagnostics(raw, groups.keySet(), monitor);
            int poolSize = Math.min(Math.max(1, threads), total);
            if (poolSize <= 1) {
                int done = 0;
                for (Map.Entry<String,List<String>> entry : toSeal.entrySet()) {
                    monitor.check("Model archiving");
                    ModelArchive.seal(raw, FilesEx.resolveInside(temporary, entry.getKey()), entry.getKey(),
                            entry.getValue(), groups.keySet(), defaults, training, observations,
                            diagnosticsBySpecies.get(entry.getKey()), monitor);
                    reportStageProgress(progressFile, "Archiving models", ++done, total, archiveStart, lastReport);
                }
            } else {
                ExecutorService pool = Executors.newFixedThreadPool(poolSize);
                List<Future<Void>> futures = new ArrayList<Future<Void>>(total);
                try {
                    ExecutorCompletionService<Void> ecs = new ExecutorCompletionService<Void>(pool);
                    for (Map.Entry<String,List<String>> entry : toSeal.entrySet()) {
                        futures.add(ecs.submit(() -> {
                            monitor.check("Model archiving");
                            ModelArchive.seal(raw, FilesEx.resolveInside(temporary, entry.getKey()), entry.getKey(),
                                    entry.getValue(), groups.keySet(), defaults, training, observations,
                                    diagnosticsBySpecies.get(entry.getKey()), monitor);
                            return null;
                        }));
                    }
                    int completed = 0;
                    while (completed < total) {
                        monitor.check("Model archiving");
                        Future<Void> done = ecs.poll(CancellationMonitor.POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                        if (done == null) continue;
                        try { done.get(); }
                        catch (ExecutionException failure) { throw unwrapIo(failure.getCause()); }
                        completed++;
                        reportStageProgress(progressFile, "Archiving models", completed, total, archiveStart, lastReport);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("Model archiving cancelled");
                } finally {
                    for (Future<Void> f : futures) f.cancel(true);
                    pool.shutdownNow();
                    try { pool.awaitTermination(5, TimeUnit.SECONDS); }
                    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
            }
            monitor.check("Model archiving");
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
            published = true;
        } finally {
            if (!published) ModelArchive.removeTemporaryDirectory(temporary);
        }

        // Single deduplicated verification pass over core inference files (.lambdas, _omission.csv, maxentResults.csv, model.json).
        final long verifyStart = System.nanoTime();
        lastReport[0] = 0L;
        reportStageProgress(progressFile, "Verifying core model files", 0, total, verifyStart, lastReport);
        Map<String,ModelArchive> verified = new LinkedHashMap<String,ModelArchive>();
        int verifyPool = Math.min(Math.max(1, threads), total);
        if (verifyPool <= 1) {
            int done = 0;
            for (String name : archivedSpecies) {
                monitor.check("Model verification");
                verified.put(name, ModelArchive.open(destination.resolve(name)));
                reportStageProgress(progressFile, "Verifying core model files", ++done, total, verifyStart, lastReport);
            }
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(verifyPool);
            List<Future<Map.Entry<String,ModelArchive>>> futures = new ArrayList<Future<Map.Entry<String,ModelArchive>>>(total);
            try {
                ExecutorCompletionService<Map.Entry<String,ModelArchive>> ecs = new ExecutorCompletionService<Map.Entry<String,ModelArchive>>(pool);
                for (final String name : archivedSpecies) {
                    futures.add(ecs.submit(() -> {
                        monitor.check("Model verification");
                        return new AbstractMap.SimpleImmutableEntry<String,ModelArchive>(name, ModelArchive.open(destination.resolve(name)));
                    }));
                }
                Map<String,ModelArchive> unordered = new HashMap<String,ModelArchive>();
                int completed = 0;
                while (completed < total) {
                    monitor.check("Model verification");
                    Future<Map.Entry<String,ModelArchive>> done = ecs.poll(CancellationMonitor.POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                    if (done == null) continue;
                    Map.Entry<String,ModelArchive> entry;
                    try { entry = done.get(); }
                    catch (ExecutionException failure) { throw unwrapIo(failure.getCause()); }
                    unordered.put(entry.getKey(), entry.getValue());
                    completed++;
                    reportStageProgress(progressFile, "Verifying core model files", completed, total, verifyStart, lastReport);
                }
                for (String name : archivedSpecies) verified.put(name, unordered.get(name));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Model verification cancelled");
            } finally {
                for (Future<Map.Entry<String,ModelArchive>> f : futures) f.cancel(true);
                pool.shutdownNow();
            }
        }

        List<Object> models = new ArrayList<Object>(total);
        List<Object> artifacts = new ArrayList<Object>();
        for (String name : archivedSpecies) {
            ModelArchive archive = verified.get(name);
            models.add(archive.description());
            artifacts.addAll(archive.coreArtifacts());
        }
        result.put("models", models);
        result.put("artifacts", artifacts);
        result.put("skippedSpecies", skippedSpecies);
    }

    private static void reportStageProgress(Path progressFile, String label, int done, int total, long startNanos, long[] lastReport) {
        if (progressFile == null || total <= 0) return;
        long now = System.nanoTime();
        if (done > 0 && done < total && now - lastReport[0] < 150_000_000L) return;
        lastReport[0] = now;
        double elapsed = Math.max(1e-6, (now - startNanos) / 1e9);
        Long eta = done >= total ? Long.valueOf(0L)
                : (done > 0 && elapsed >= 0.3 ? Long.valueOf((long) Math.ceil((total - done) * elapsed / done)) : null);
        TrainingProgress.progress(progressFile, label + " (" + done + "/" + total + ")", 100.0 * done / total, eta);
    }

    private static IOException unwrapIo(Throwable cause) {
        if (cause instanceof IOException) return (IOException) cause;
        if (cause instanceof RuntimeException) throw (RuntimeException) cause;
        if (cause instanceof Error) throw (Error) cause;
        return new IOException(cause);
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
        return inputIdentity(source, true, 1, null, null);
    }

    static List<Path> collectInputFiles(Path source, Map<String,Path> outRelative) throws IOException {
        return collectInputFiles(source, outRelative, null);
    }

    static List<Path> collectInputFiles(Path source, Map<String,Path> outRelative, CancellationMonitor cancel) throws IOException {
        if (cancel != null) cancel.check("Training input audit");
        Path path = source.toAbsolutePath().normalize();
        List<Path> ordered = new ArrayList<Path>();
        if (Files.isDirectory(path)) {
            Map<String,Path> sorted = new TreeMap<String,Path>();
            int seen = 0;
            try (Stream<Path> stream = Files.walk(path)) {
                Iterator<Path> files = stream.iterator();
                while (files.hasNext()) {
                    if (cancel != null && (++seen & 255) == 0) cancel.check("Training input audit");
                    Path file = files.next();
                    if (Files.isRegularFile(file)) sorted.put(path.relativize(file).toString().replace(File.separatorChar, '/'), file);
                }
            }
            if (sorted.isEmpty()) throw new IOException("Empty training input directory: " + path);
            if (outRelative != null) outRelative.putAll(sorted);
            ordered.addAll(sorted.values());
        } else {
            for (Path related : BackendTraining.inputFiles(path)) {
                if (cancel != null) cancel.check("Training input audit");
                if (!Files.isRegularFile(related)) throw new IOException("Missing training input: " + related);
                if (outRelative != null) outRelative.put(related.getFileName().toString(), related);
                ordered.add(related);
            }
        }
        return ordered;
    }

    static Map<String,Object> inputIdentity(Path source, boolean hashContents, int threads,
            BiConsumer<Integer,Integer> progress) throws IOException {
        return inputIdentity(source, hashContents, threads, progress, null);
    }

    static Map<String,Object> inputIdentity(Path source, boolean hashContents, int threads,
            BiConsumer<Integer,Integer> progress, CancellationMonitor cancel) throws IOException {
        CancellationMonitor monitor = cancel != null ? cancel : CancellationMonitor.none();
        monitor.check("Training input audit");
        Path path = source.toAbsolutePath().normalize();
        Map<String,Object> result = new LinkedHashMap<String,Object>();
        result.put("path", path.toString());
        Map<String,Path> discovered = new TreeMap<String,Path>();
        collectInputFiles(path, discovered, monitor);
        Map<String,Object> entries = new TreeMap<String,Object>();
        if (!hashContents) {
            result.put("mode", "metadata");
            int count = 0;
            int total = discovered.size();
            for (Map.Entry<String,Path> entry : discovered.entrySet()) {
                monitor.check("Training input audit");
                BasicFileAttributes attrs = Files.readAttributes(entry.getValue(), BasicFileAttributes.class);
                entries.put(entry.getKey(), JobStore.map("bytes", attrs.size(), "modified", attrs.lastModifiedTime().toString()));
                count++;
                if (progress != null) progress.accept(count, total);
            }
            result.put("files", entries);
            return result;
        }
        int total = discovered.size();
        int poolSize = Math.min(Math.max(1, threads), total);
        if (poolSize <= 1) {
            int count = 0;
            for (Map.Entry<String,Path> entry : discovered.entrySet()) {
                monitor.check("Training input audit");
                entries.put(entry.getKey(), FilesEx.sha256(entry.getValue(), monitor));
                count++;
                if (progress != null) progress.accept(count, total);
            }
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(poolSize);
            List<Future<Map.Entry<String,String>>> futures = new ArrayList<Future<Map.Entry<String,String>>>(total);
            try {
                ExecutorCompletionService<Map.Entry<String,String>> ecs = new ExecutorCompletionService<Map.Entry<String,String>>(pool);
                AtomicInteger done = new AtomicInteger();
                for (Map.Entry<String,Path> entry : discovered.entrySet()) {
                    final String key = entry.getKey();
                    final Path file = entry.getValue();
                    futures.add(ecs.submit(() -> {
                        monitor.check("Training input audit");
                        String hash = FilesEx.sha256(file, monitor);
                        int finished = done.incrementAndGet();
                        if (progress != null) progress.accept(finished, total);
                        return new AbstractMap.SimpleImmutableEntry<String,String>(key, hash);
                    }));
                }
                int completed = 0;
                while (completed < total) {
                    monitor.check("Training input audit");
                    Future<Map.Entry<String,String>> ready = ecs.poll(CancellationMonitor.POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                    if (ready == null) continue;
                    Map.Entry<String,String> item;
                    try { item = ready.get(); }
                    catch (ExecutionException failure) { throw unwrapIo(failure.getCause()); }
                    entries.put(item.getKey(), item.getValue());
                    completed++;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Training input audit cancelled");
            } finally {
                for (Future<Map.Entry<String,String>> f : futures) f.cancel(true);
                pool.shutdownNow();
            }
        }
        result.put("files", entries);
        return result;
    }
}
