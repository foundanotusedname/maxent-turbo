package density.desktop;

import density.DesktopInputs;
import density.backend.FilesEx;
import density.backend.JobService;
import density.backend.Json;
import density.backend.JvmArguments;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static density.DesktopText.text;

/** Coordinates isolated backend jobs. Every public operation except discovery is single-flight. */
public final class DesktopJobs {
    private static final String PLAN = "desktop-training.json";
    private final Path backendJar;
    private final AtomicReference<Operation> running = new AtomicReference<>();

    public DesktopJobs(Path backendJar) {
        this.backendJar = backendJar.toAbsolutePath().normalize();
    }

    public List<String> readSpecies(Path path) throws IOException {
        return DesktopInputs.species(path);
    }

    public List<Map.Entry<String,Integer>> readSpeciesCounts(Path path) throws IOException {
        return new ArrayList<>(DesktopInputs.speciesCounts(path).entrySet());
    }

    public List<String> readTrainingLayers(Path path) throws IOException {
        return DesktopInputs.trainingLayers(path);
    }

    public List<Map<String,Object>> discoverModels(Path path) throws IOException {
        return DesktopModels.discover(path);
    }

    public Map<String,Object> train(Map<String,Object> config, Consumer<Map<String,Object>> events) throws Exception {
        return run(events, operation -> {
            Path outputs = path(config, "outputDirectory");
            Map<String,Object> options = object(config.get("options"));
            int reps = options.get("replicates") instanceof Number ? ((Number) options.get("replicates")).intValue() : 1;
            validateOutputConfig(config, false, reps > 1);
            Path run = newRun(outputs);
            Map<String,Object> request = trainingRequest(config, run.resolve("training"));
            Map<String,Object> stored = Json.object(Json.parse(Json.stringify(jsonValues(config))));
            FilesEx.writeJson(run.resolve(PLAN), stored);
            Path job = run.resolve("training");
            Path submit = requestFile(run, "train-submit", map("kind", "train-archive", "request", request,
                    "workerHeapMiB", config.getOrDefault("workerHeapMiB", 512)));
            operation.job(job);
            command(operation, false, "submit", submit.toString());
            return afterTraining(stored, run, awaitTraining(operation, job), operation);
        });
    }

    public Map<String,Object> infer(Map<String,Object> config, Consumer<Map<String,Object>> events) throws Exception {
        return run(events, operation -> {
            Path outputs = path(config, "outputDirectory");
            Path run = newRun(outputs);
            List<Map<String,Object>> models = importModels(config, run, operation);
            Map<String,Object> request = projectionRequest(config, models, run.resolve("projection"));
            return project(request, run, operation);
        });
    }

    public Map<String,Object> preflight(Map<String,Object> config, Consumer<Map<String,Object>> events) throws Exception {
        return run(events, operation -> {
            Path scratch = Files.createTempDirectory("maxent-preflight-");
            try {
                Path job = path(config, "outputDirectory").resolve(".maxent-jobs").resolve(UUID.randomUUID().toString()).resolve("projection");
                List<Map<String,Object>> models = importModels(config, scratch, operation);
                Map<String,Object> request = projectionRequest(config, models, job);
                return check(request, scratch, operation);
            } finally {
                DesktopModels.deleteStaging(scratch);
            }
        });
    }

    public Map<String,Object> resume(Path job, Consumer<Map<String,Object>> events) throws Exception {
        return run(events, operation -> {
            Path directory = job.toAbsolutePath().normalize();
            Map<String,Object> wrapper = Json.read(directory.resolve("request.json"));
            operation.job(directory);
            if ("matrix-project".equals(wrapper.get("kind")))
                return command(operation, true, "resume", directory.toString());
            if (!"train-archive".equals(wrapper.get("kind")))
                throw new IOException(text("Select a training or matrix projection job folder.", "请选择训练或矩阵投影作业目录。"));
            Path parent = directory.getParent();
            Path plan = parent.resolve(PLAN);
            if (!Files.isRegularFile(plan)) return command(operation, false, "resume", directory.toString());
            Map<String,Object> config = Json.read(plan);
            Map<String,Object> request = Json.object(wrapper.get("request"));
            Path outputRoot = path(config, "outputDirectory");
            if (!parent.getParent().equals(outputRoot.resolve(".maxent-jobs"))
                    || !directory.equals(path(request, "outputDirectory")) || !directory.equals(parent.resolve("training")))
                throw new IOException(text("Select the job folder that matches the saved desktop job configuration.",
                        "请选择与已保存的桌面作业配置相符的目录。"));
            Map<String,Object> result = resumeTraining(operation, directory);
            return afterTraining(config, parent, result, operation);
        });
    }

    public void cancel() throws Exception {
        Operation operation = running.get();
        if (operation == null) return;
        operation.cancelled = true;
        while (running.get() == operation && !operation.forceCancelled) {
            Process proc = operation.activeProcess;
            if (operation.activeStateless && proc != null) {
                destroyProcessTree(proc);
                return;
            }
            Path job = operation.job;
            if (job != null) {
                if (writeCancelMarker(job)) return;
            }
            Thread.sleep(100);
        }
    }

    /** Force-terminates the active command/worker process tree after ensuring CANCEL is persisted. */
    public void forceCancel() throws Exception {
        Operation operation = running.get();
        if (operation == null) return;
        operation.cancelled = true;
        operation.forceCancelled = true;
        Path job = operation.job;
        if (job != null) {
            try { writeCancelMarker(job); }
            catch (IOException | RuntimeException ignored) { /* Proceed to terminate hung process tree. */ }
        }
        Process proc = operation.activeProcess;
        if (proc != null) destroyProcessTree(proc);
        if (job != null) killActiveJobWorker(job);
        Thread worker = operation.workerThread;
        if (worker != null) worker.interrupt();
    }

    private static boolean writeCancelMarker(Path job) throws IOException {
        if (Files.isRegularFile(job.resolve("request.json"))) {
            Map<String,Object> state = JobService.cancel(job);
            Object attempt = state.get("attemptDirectory");
            if (attempt instanceof String) {
                Path attemptDir = Paths.get((String) attempt).normalize();
                if (Files.isDirectory(attemptDir)) {
                    try {
                        Files.write(attemptDir.resolve("CANCEL"), new byte[0],
                                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                    } catch (IOException ignored) { /* Parent job CANCEL is already durable. */ }
                }
            }
            String status = String.valueOf(state.get("status"));
            return Boolean.TRUE.equals(state.get("cancellationRequested"))
                    || "completed".equals(status) || "failed".equals(status) || "cancelled".equals(status);
        }
        if (Files.isDirectory(job)) {
            Files.write(job.resolve("CANCEL"), new byte[0],
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        }
        return false;
    }

    private static void killActiveJobWorker(Path job) {
        if (!Files.isRegularFile(job.resolve("request.json"))) return;
        try {
            Map<String,Object> status = JobService.status(job);
            if (!Boolean.TRUE.equals(status.get("workerActive"))) return;
            long pid = parseWorkerPid(status.get("worker"));
            if (pid > 0 && pid != selfPid()) killPidTree(pid);
        } catch (IOException | RuntimeException ignored) {
            // Worker already exited or status unavailable.
        }
    }

    static long parseWorkerPid(Object workerField) {
        if (!(workerField instanceof String)) return -1L;
        String text = (String) workerField;
        int at = text.indexOf('@');
        String prefix = at > 0 ? text.substring(0, at) : text;
        try {
            long pid = Long.parseLong(prefix.trim());
            return pid > 0 ? pid : -1L;
        } catch (NumberFormatException invalid) {
            return -1L;
        }
    }

    private static long selfPid() {
        return parseWorkerPid(ManagementFactory.getRuntimeMXBean().getName());
    }

    static void destroyProcessTree(Process process) {
        if (process == null) return;
        long pid = processPid(process);
        if (pid > 0 && pid != selfPid()) {
            killPidTree(pid);
        }
        try { process.destroyForcibly(); }
        catch (RuntimeException ignored) { /* Already exited. */ }
    }

    private static long processPid(Process process) {
        try {
            Method pidMethod = Process.class.getMethod("pid");
            Object result = pidMethod.invoke(process);
            return result instanceof Number ? ((Number) result).longValue() : -1L;
        } catch (Exception unavailable) {
            return -1L;
        }
    }

    private static void killPidTree(long pid) {
        if (pid <= 0 || pid == selfPid()) return;
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        if (windows) {
            try {
                Process killer = new ProcessBuilder("taskkill", "/PID", Long.toString(pid), "/T", "/F")
                        .redirectErrorStream(true).start();
                try (BufferedReader ignored = reader(killer.getInputStream())) {
                    while (ignored.readLine() != null) { /* drain */ }
                } catch (IOException ignored) { /* ignore */ }
                killer.waitFor(5, TimeUnit.SECONDS);
                if (killer.isAlive()) killer.destroyForcibly();
            } catch (Exception ignored) {
                // Fall through to ProcessHandle reflection below.
            }
        }
        // Cross-platform Java 9+ ProcessHandle tree termination (safe on Java 8 via reflection).
        try {
            Class<?> handleClass = Class.forName("java.lang.ProcessHandle");
            Method ofMethod = handleClass.getMethod("of", long.class);
            Object optional = ofMethod.invoke(null, pid);
            Method isPresent = optional.getClass().getMethod("isPresent");
            if (!Boolean.TRUE.equals(isPresent.invoke(optional))) return;
            Object root = optional.getClass().getMethod("get").invoke(optional);
            Method descendantsMethod = handleClass.getMethod("descendants");
            Method destroyForcibly = handleClass.getMethod("destroyForcibly");
            Object streamObj = descendantsMethod.invoke(root);
            if (streamObj instanceof Stream) {
                List<Object> children = new ArrayList<>();
                try (Stream<?> stream = (Stream<?>) streamObj) {
                    stream.forEach(children::add);
                }
                Collections.reverse(children);
                for (Object child : children) {
                    try { destroyForcibly.invoke(child); } catch (Exception ignored) { /* already gone */ }
                }
            }
            destroyForcibly.invoke(root);
        } catch (Exception ignored) {
            // Running on Java 8 or handle already gone.
        }
    }

    private Map<String,Object> run(Consumer<Map<String,Object>> events, Work action) throws Exception {
        Operation operation = new Operation(events, Thread.currentThread());
        if (!running.compareAndSet(null, operation))
            throw new IllegalStateException(text("Another job is already running.", "已有作业正在运行。"));
        try {
            return action.perform(operation);
        } finally {
            running.compareAndSet(operation, null);
        }
    }

    private static Path newRun(Path output) throws IOException {
        Path root = output.resolve(".maxent-jobs");
        DesktopModels.ensureDirectory(root);
        return Files.createDirectory(root.resolve(UUID.randomUUID().toString()));
    }

    private Map<String,Object> trainingRequest(Map<String,Object> config, Path job) throws IOException {
        Path samples = path(config, "samples");
        Path environment = path(config, "environment");
        List<String> foundSpecies = readSpecies(samples);
        Set<Object> selected = new LinkedHashSet<>(items(config.get("species")));
        if (selected.isEmpty()) throw new IllegalArgumentException(text("Select at least one species to train.", "请至少选择一个要训练的物种。"));
        if (!foundSpecies.containsAll(selected))
            throw new IllegalArgumentException(text("The species in the sample file have changed. Reload the file.",
                    "样点文件中的物种已变化。请重新加载文件。"));
        List<String> excludes = new ArrayList<>(foundSpecies);
        excludes.removeAll(selected);
        Set<String> foundLayers = new LinkedHashSet<>(readTrainingLayers(environment));
        if (foundLayers.isEmpty())
            throw new IllegalArgumentException(text("The training environment contains no usable layers or SWD variables.",
                    "训练环境中没有可用的图层或 SWD 变量。"));
        List<String> categorical = new ArrayList<>();
        for (Object object : items(config.get("layers"))) {
            Map<String,Object> layer = Json.object(object);
            String name = (String) layer.get("name");
            if (!foundLayers.contains(name))
                throw new IllegalArgumentException(text("Reload the training environment. A selected layer is missing: ",
                        "请重新加载训练环境。缺少选中的图层：") + name);
            if (Boolean.TRUE.equals(layer.get("categorical"))) categorical.add(name);
            if (Boolean.TRUE.equals(layer.get("shared")) && !Files.isDirectory(environment))
                throw new IllegalArgumentException(text("Shared layers require a raster grid. Remove the shared designation from SWD variable: ",
                        "共享图层必须是栅格。请取消此 SWD 变量的共享标记：") + name);
        }
        Map<String,Object> options = new LinkedHashMap<>(object(config.get("options")));
        if (!Files.isDirectory(environment) && options.containsKey("biasFile"))
            throw new IllegalArgumentException(text("A bias raster requires raster environmental layers for training.",
                    "使用偏差栅格时，训练环境图层也必须是栅格。"));
        options.put("prefixes", false);
        if (!excludes.isEmpty()) options.put("togglespeciesselected", excludes);
        if (!categorical.isEmpty()) options.put("togglelayertype", categorical);
        options.put("outputformat", config.getOrDefault("outputScale", "cloglog"));
        Map<String,Object> request = map("samples", samples.toString(), "environment", environment.toString(),
                "outputDirectory", job.toString(), "options", options, "progressSnapshots", true);
        if (Boolean.TRUE.equals(config.get("skipInputAudit"))) request.put("skipInputAudit", true);
        return request;
    }

    private Map<String,Object> resumeTraining(Operation operation, Path job) throws Exception {
        FutureTask<Map<String,Object>> launcher = new FutureTask<>(() -> command(operation, false, "resume", job.toString()));
        Thread worker = new Thread(launcher, "maxent-training-resume");
        worker.setDaemon(true);
        worker.start();
        TrainingPoll poll = new TrainingPoll(job);
        while (!launcher.isDone()) {
            if (operation.forceCancelled) {
                launcher.cancel(true);
                throw new CancellationException(text("Training cancelled.", "训练已取消。"));
            }
            try { poll.read(JobService.status(job), operation); }
            catch (IOException brieflyUnavailable) { /* The next snapshot is atomic. */ }
            try { Thread.sleep(350); }
            catch (InterruptedException interrupted) {
                if (operation.cancelled || operation.forceCancelled) {
                    launcher.cancel(true);
                    throw new CancellationException(text("Training cancelled.", "训练已取消。"));
                }
                throw interrupted;
            }
        }
        try {
            return launcher.get();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Exception) throw (Exception) failure.getCause();
            throw failure;
        }
    }

    private static Map<String,Object> awaitTraining(Operation operation, Path job) throws Exception {
        TrainingPoll poll = new TrainingPoll(job);
        int inactive = 0;
        while (true) {
            if (operation.forceCancelled) throw new CancellationException(text("Training cancelled.", "训练已取消。"));
            Map<String,Object> status = JobService.status(job);
            String state = (String) status.get("status");
            poll.read(status, operation);
            switch (state) {
                case "completed": return Json.read(job.resolve("result.json"));
                case "cancelled": throw new CancellationException(text("Training cancelled.", "训练已取消。"));
                case "failed":
                    if (operation.cancelled) throw new CancellationException(text("Training cancelled.", "训练已取消。"));
                    throw new IOException(text("Training failed: ", "训练失败：")
                            + status.getOrDefault("error", text("See the job log.", "请查看作业日志。")));
                default: break;
            }
            boolean workerActive = Boolean.TRUE.equals(status.get("workerActive"));
            if (operation.cancelled && !workerActive) {
                Map<String,Object> recheck = JobService.status(job);
                if ("completed".equals(recheck.get("status"))) return Json.read(job.resolve("result.json"));
                throw new CancellationException(text("Training cancelled.", "训练已取消。"));
            }
            inactive = workerActive ? 0 : inactive + 1;
            if (inactive >= 60)
                throw new IOException(text("The training process failed to start or stopped responding. Resume from the job folder.",
                        "训练进程未能启动或已停止响应。请从作业目录续跑。"));
            try { Thread.sleep(350); }
            catch (InterruptedException interrupted) {
                if (operation.cancelled || operation.forceCancelled)
                    throw new CancellationException(text("Training cancelled.", "训练已取消。"));
                throw interrupted;
            }
        }
    }

    private static final class TrainingPoll {
        private final Path job;
        private final Map<Path,Long> positions = new LinkedHashMap<>();
        private String before = "";
        private String state = "";

        TrainingPoll(Path job) { this.job = job; }

        void read(Map<String,Object> status, Operation operation) {
            String next = String.valueOf(status.get("status"));
            if (!next.equals(state)) {
                state = next;
                if ("queued".equals(state)) operation.stage(text("Training queued", "训练已排队"));
                if ("running".equals(state)) operation.stage(text("Training in progress", "正在训练"));
            }
            tail(job.resolve("audit.log"), operation);
            Object current = status.get("attemptDirectory");
            Path attempt = current instanceof String ? Paths.get((String) current).normalize() : null;
            if (attempt != null && !attempt.startsWith(job.resolve("training-attempts"))) attempt = null;
            Path snapshot = null;
            if (attempt != null && Files.isRegularFile(attempt.resolve("training-progress.json"))) {
                snapshot = attempt.resolve("training-progress.json");
            } else if (Files.isRegularFile(job.resolve("training-progress.json"))) {
                snapshot = job.resolve("training-progress.json");
            }
            if (snapshot != null) {
                try {
                    Map<String,Object> progress = Json.read(snapshot);
                    String signature = Json.stringify(progress);
                    if (!signature.equals(before)) operation.emit(progress);
                    before = signature;
                } catch (IOException ignored) {
                    // Windows can briefly hold the snapshot during an atomic replace.
                }
            }
            if (attempt != null) {
                tail(attempt.resolve("training/maxent.log"), operation);
                tail(attempt.resolve("training-stderr.log"), operation);
            }
        }

        private void tail(Path file, Operation operation) {
            tailLog(file, positions, line -> operation.emit(map("event", "log", "message", line)));
        }
    }

    static final long MAX_TAIL_WINDOW_BYTES = 64L * 1024L;

    /**
     * Reads newly appended log lines without a per-tick line cap. When the unread backlog exceeds
     * {@link #MAX_TAIL_WINDOW_BYTES}, fast-forwards to the latest window and emits a skip notice so
     * verbose logs never lag behind or freeze the UI.
     */
    static void tailLog(Path file, Map<Path,Long> positions, Consumer<String> onLine) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            long length = input.length();
            long previous = positions.getOrDefault(file, 0L);
            long pos = previous > length ? 0L : previous;
            if (pos >= length) {
                positions.put(file, length);
                return;
            }
            long unread = length - pos;
            boolean skipped = false;
            long skippedBytes = 0L;
            if (unread > MAX_TAIL_WINDOW_BYTES) {
                long target = length - MAX_TAIL_WINDOW_BYTES;
                skippedBytes = target - pos;
                pos = target;
                skipped = true;
            }
            int toRead = (int) Math.min(MAX_TAIL_WINDOW_BYTES, length - pos);
            byte[] buf = new byte[toRead];
            input.seek(pos);
            input.readFully(buf);
            int startOffset = 0;
            if (skipped) {
                int nl = -1;
                for (int i = 0; i < toRead; i++) {
                    if (buf[i] == '\n') { nl = i; break; }
                }
                if (nl >= 0) {
                    startOffset = nl + 1;
                    skippedBytes += startOffset;
                }
                double skippedKiB = skippedBytes / 1024.0;
                onLine.accept(String.format(Locale.ROOT,
                        text("... [skipped %.1f KiB of verbose log backlog to show latest entries] ...",
                             "... [日志积压过大，已快进跳过 %.1f KiB，以下显示最新日志] ..."),
                        skippedKiB));
            }
            int lastNewline = -1;
            for (int i = toRead - 1; i >= startOffset; i--) {
                if (buf[i] == '\n' || buf[i] == '\r') { lastNewline = i; break; }
            }
            int endOffset;
            if (lastNewline >= startOffset) {
                endOffset = lastNewline + 1;
            } else if (skipped) {
                endOffset = toRead;
            } else {
                positions.put(file, pos);
                return;
            }
            if (endOffset > startOffset) {
                String chunk = new String(buf, startOffset, endOffset - startOffset, StandardCharsets.UTF_8);
                int lineStart = 0;
                int chunkLen = chunk.length();
                for (int i = 0; i < chunkLen; i++) {
                    char c = chunk.charAt(i);
                    if (c == '\n' || c == '\r') {
                        if (i > lineStart) onLine.accept(chunk.substring(lineStart, i));
                        if (c == '\r' && i + 1 < chunkLen && chunk.charAt(i + 1) == '\n') i++;
                        lineStart = i + 1;
                    }
                }
                if (lineStart < chunkLen) onLine.accept(chunk.substring(lineStart));
            }
            positions.put(file, pos + endOffset);
        } catch (IOException ignored) {
            // Logs can still be read from the job directory.
        }
    }

    private Map<String,Object> afterTraining(Map<String,Object> config, Path run, Map<String,Object> result,
            Operation operation) throws Exception {
        operation.clearJob();
        operation.check();
        Path outputs = path(config, "outputDirectory");
        List<?> rawModels = items(result.get("models"));
        int total = rawModels.size();
        long publishStart = System.nanoTime();
        long[] lastReport = {0L};
        operation.stage(text("Publishing trained models", "正在发布训练后的模型"));
        emitStageProgress(operation, text("Publishing models", "正在发布模型"), 0, total, publishStart, lastReport);
        List<Map<String,Object>> models = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (Object item : rawModels) {
            operation.check();
            Map<String,Object> model = Json.object(item);
            String species = (String) model.get("id");
            String id = DesktopModels.safeId(species, "species");
            if (!ids.add(id.toLowerCase(Locale.ROOT)))
                throw new IOException(text("Multiple training species map to the same output folder: ",
                        "多个训练物种对应同一输出目录：") + species);
            Path published = DesktopModels.publish(path(model, "directory"), outputs, species, (String) model.get("packageId"));
            models.add(DesktopModels.archivePublished(published));
            emitStageProgress(operation, text("Publishing models", "正在发布模型"), models.size(), total, publishStart, lastReport);
        }
        if (models.isEmpty()) throw new IOException(text("Training produced no models to publish.", "训练未生成可发布的模型。"));
        if (items(config.get("scenarios")).isEmpty())
            return map("status", "completed", "models", models, "outputDirectory", outputs.toString());
        Path job = run.resolve("projection");
        Map<String,Object> projection;
        if (Files.isRegularFile(job.resolve("request.json"))) {
            operation.job(job);
            projection = command(operation, true, "resume", job.toString());
        } else {
            projection = project(projectionRequest(config, models, job), run, operation);
        }
        projection.put("models", models);
        return projection;
    }

    private static void emitStageProgress(Operation operation, String label, int done, int total,
            long startNanos, long[] lastReport) {
        if (total <= 0) return;
        long now = System.nanoTime();
        if (done > 0 && done < total && now - lastReport[0] < 100_000_000L) return;
        lastReport[0] = now;
        double elapsed = Math.max(1e-6, (now - startNanos) / 1e9);
        Long eta = done >= total ? Long.valueOf(0L)
                : (done > 0 && elapsed >= 0.3 ? Long.valueOf((long) Math.ceil((total - done) * elapsed / done)) : null);
        operation.emit(map("event", "progress", "scope", "stage",
                "message", label + " (" + done + "/" + total + ")",
                "percent", 100.0 * done / total,
                "eta_seconds", eta));
    }

    private List<Map<String,Object>> importModels(Map<String,Object> config, Path run, Operation operation) throws Exception {
        operation.clearJob();
        List<Map<String,Object>> models = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (Object item : items(config.get("models"))) {
            operation.check();
            Map<String,Object> source = Json.object(item);
            if (!Boolean.TRUE.equals(source.get("ready")))
                throw new IOException(text("Selected model unavailable: ", "选中的模型不可用：") + source.get("label"));
            String id = DesktopModels.safeId((String) source.get("id"), "species");
            if (!ids.add(id.toLowerCase(Locale.ROOT)))
                throw new IOException(text("Duplicate species ID in the batch: ", "批次中存在重复的物种 ID：") + id);
            Path target = path(source, "path");
            if (!"archive".equals(source.get("sourceKind"))) {
                operation.stage(text("Importing model ", "正在导入模型 ") + source.get("label"));
                target = run.resolve("imported").resolve(id);
                DesktopModels.ensureDirectory(target.getParent());
                Map<String,Object> request = map("outputDirectory", target.toString());
                if ("legacy".equals(source.get("sourceKind"))) {
                    request.put("sourceDirectory", path(source, "path").toString());
                    request.put("speciesId", source.get("label"));
                    request.put("includeDiagnostics", false);
                } else {
                    request.put("lambdas", path(source, "path").toString());
                }
                Path input = requestFile(run, "import-" + id, request);
                command(operation, false, "model-import", input.toString());
            }
            Map<String,Object> archived = DesktopModels.archive(target);
            archived.put("id", id);
            archived.put("label", source.get("label"));
            models.add(archived);
        }
        return models;
    }

    static String normalizeGlobalMode(Object value) {
        String mode = value == null ? DesktopTables.Scenarios.MODE_BOTH : String.valueOf(value).trim().toLowerCase(Locale.ROOT);
        if (DesktopTables.Scenarios.MODE_CONTINUOUS.equals(mode) || DesktopTables.Scenarios.MODE_BINARY.equals(mode)
                || DesktopTables.Scenarios.MODE_BOTH.equals(mode)) return mode;
        throw new IllegalArgumentException(text("Unknown global output mode: ", "未知的全局输出模式：") + value);
    }

    static String resolveScenarioMode(Object value, String globalMode) {
        if (value == null) return globalMode;
        String mode = String.valueOf(value).trim().toLowerCase(Locale.ROOT);
        if (mode.isEmpty() || DesktopTables.Scenarios.MODE_GLOBAL.equals(mode)) return globalMode;
        if (DesktopTables.Scenarios.MODE_CONTINUOUS.equals(mode) || DesktopTables.Scenarios.MODE_BINARY.equals(mode)
                || DesktopTables.Scenarios.MODE_BOTH.equals(mode)) return mode;
        throw new IllegalArgumentException(text("Unknown scenario output mode: ", "未知的情景输出模式：") + value);
    }

    static void validateOutputConfig(Map<String,Object> config, boolean requireScenario, boolean replicated) {
        List<?> scenarios = items(config.get("scenarios"));
        if (scenarios.isEmpty()) {
            if (requireScenario) {
                throw new IllegalArgumentException(text("Enable or add at least one projection scenario.",
                        "请至少添加并勾选一个预测/推理情景。"));
            }
            return;
        }
        String globalMode = normalizeGlobalMode(config.get("outputMode"));
        boolean wantMean = !Boolean.FALSE.equals(config.get("exportMean"));
        boolean wantStd = !Boolean.FALSE.equals(config.get("exportStddev"));
        boolean wantClamp = Boolean.TRUE.equals(config.get("clampingProduct"));
        boolean hasContinuous = wantMean || wantClamp || (wantStd && replicated);
        boolean hasBinary = !items(config.get("thresholds")).isEmpty() || config.containsKey("customThreshold");
        boolean anyBinary = false;
        boolean anyContinuous = false;
        for (Object item : scenarios) {
            Map<String,Object> scene = Json.object(item);
            String effective = resolveScenarioMode(scene.get("outputMode"), globalMode);
            if (DesktopTables.Scenarios.MODE_BINARY.equals(effective) || DesktopTables.Scenarios.MODE_BOTH.equals(effective))
                anyBinary = true;
            if (DesktopTables.Scenarios.MODE_CONTINUOUS.equals(effective) || DesktopTables.Scenarios.MODE_BOTH.equals(effective))
                anyContinuous = true;
        }
        if (anyBinary && !hasBinary) {
            throw new IllegalArgumentException(text(
                    "At least one enabled scenario outputs binary maps. Select at least one threshold rule or enter a custom threshold.",
                    "已勾选的推理情景包含二值化输出，请至少选择一个二值化阈值规则或填写自定义阈值。"));
        }
        if (anyContinuous && !hasContinuous) {
            throw new IllegalArgumentException(text(
                    "Continuous output requires mean.tif, stddev.tif (with replicates > 1), or clamping.tif; otherwise choose 'Binary only'.",
                    "包含连续图输出的情景请至少勾选 mean.tif、stddev.tif（多折时）或 clamping.tif，否则请切换为「仅二值」模式。"));
        }
    }

    static Map<String,Object> projectionRequest(Map<String,Object> config, List<Map<String,Object>> packages,
            Path job) throws IOException {
        if (packages.isEmpty()) throw new IllegalArgumentException(text("Select at least one model.", "请至少选择一个模型。"));
        String scale = (String) config.getOrDefault("outputScale", "cloglog");
        Set<String> required = new LinkedHashSet<>();
        List<Object> models = new ArrayList<>();
        boolean replicated = false;
        for (Map<String,Object> pkg : packages) {
            if (!Boolean.TRUE.equals(pkg.get("ready")))
                throw new IOException(text("Model unavailable: ", "模型不可用：") + pkg.get("label") + " " + pkg.get("error"));
            if ("cumulative".equals(scale) && !Boolean.TRUE.equals(pkg.get("hasCumulative")))
                throw new IOException(text("The selected model lacks the omission rate table required for cumulative output: ",
                        "选中的模型缺少累积输出所需的遗漏率表：") + pkg.get("label"));
            for (Object variable : items(pkg.get("variables"))) required.add((String) variable);
            replicated |= ((Number) pkg.get("memberCount")).intValue() > 1;
            models.add(map("id", pkg.get("id"), "package", path(pkg, "path").toString(),
                    "predictionOptions", object(config.get("predictionOptions"))));
        }
        validateOutputConfig(config, true, replicated);

        String globalMode = normalizeGlobalMode(config.get("outputMode"));
        boolean wantMean = !Boolean.FALSE.equals(config.get("exportMean"));
        boolean wantStd = !Boolean.FALSE.equals(config.get("exportStddev"));
        boolean wantClamp = Boolean.TRUE.equals(config.get("clampingProduct"));

        Map<String,Path> shared = staticLayers(config);
        List<Map<String,Object>> sceneTargets = new ArrayList<>();
        List<String> sceneModes = new ArrayList<>();
        boolean anyContinuous = false;
        boolean anyBinary = false;
        for (Object value : items(config.get("scenarios"))) {
            Map<String,Object> scene = Json.object(value);
            String effectiveMode = resolveScenarioMode(scene.get("outputMode"), globalMode);
            if (!DesktopTables.Scenarios.MODE_BINARY.equals(effectiveMode)) anyContinuous = true;
            if (!DesktopTables.Scenarios.MODE_CONTINUOUS.equals(effectiveMode)) anyBinary = true;
            Path directory = path(scene, "directory");
            Map<String,Path> dynamic = DesktopInputs.projectionRasters(directory);
            Map<String,Object> layers = new LinkedHashMap<>();
            for (String variable : required) {
                Path common = shared.get(variable);
                Path local = dynamic.get(variable);
                if (common != null && local != null && !common.equals(local))
                    throw new IOException(String.format(Locale.ROOT, text(
                            "Scenario '%s' contains a layer with the same name as a shared layer: %s",
                            "情景「%s」包含与共享图层同名的图层：%s"), scene.get("label"), variable));
                if (common != null || local != null) layers.put(variable, (common != null ? common : local).toString());
            }
            Map<String,Object> target = map("id", scene.get("id"), "layers", layers);
            if (scene.containsKey("epsg")) target.put("epsg", scene.get("epsg"));
            if (scene.containsKey("projectedCrs")) target.put("projectedCrs", scene.get("projectedCrs"));
            sceneTargets.add(target);
            sceneModes.add(effectiveMode);
        }

        List<Object> products = new ArrayList<>();
        List<String> continuousIds = new ArrayList<>();
        List<String> binaryIds = new ArrayList<>();
        List<String> allProductIds = new ArrayList<>();
        if (anyContinuous) {
            if (wantMean) {
                products.add(map("id", "mean", "kind", "continuous", "statistic", "mean"));
                continuousIds.add("mean");
                allProductIds.add("mean");
            }
            if (wantStd && replicated) {
                products.add(map("id", "stddev", "kind", "continuous", "statistic", "std"));
                continuousIds.add("stddev");
                allProductIds.add("stddev");
            }
            if (wantClamp) {
                products.add(map("id", "clamping", "kind", "clamping", "statistic", "mean"));
                continuousIds.add("clamping");
                allProductIds.add("clamping");
            }
        }
        if (anyBinary) {
            for (Object rule : items(config.get("thresholds"))) {
                String normalized = DesktopModels.RULES.get(rule);
                if (normalized == null)
                    throw new IllegalArgumentException(text("Unknown binary threshold rule: ", "未知的二值化阈值规则：") + rule);
                for (Map<String,Object> pkg : packages) {
                    if (!items(object(pkg.get("thresholds")).get(scale)).contains(rule))
                        throw new IOException(String.format(Locale.ROOT, text(
                                "Model '%s' lacks the %s threshold for the %s output scale.",
                                "模型「%1$s」缺少 %3$s 输出尺度对应的 %2$s 阈值。"), pkg.get("label"), rule, scale));
                }
                String id = "binary_" + rule;
                products.add(map("id", id, "kind", "binary", "statistic", "mean", "threshold", normalized));
                binaryIds.add(id);
                allProductIds.add(id);
            }
            if (config.containsKey("customThreshold")) {
                products.add(map("id", "binary_custom", "kind", "binary", "statistic", "mean",
                        "threshold", config.get("customThreshold")));
                binaryIds.add("binary_custom");
                allProductIds.add("binary_custom");
            }
        }
        if (products.isEmpty()) {
            throw new IllegalArgumentException(text(
                    "No raster products are enabled for the selected scenarios.",
                    "所选情景未启用任何输出栅格产物。"));
        }

        List<Object> scenes = new ArrayList<>(sceneTargets.size());
        for (int i = 0; i < sceneTargets.size(); i++) {
            Map<String,Object> target = sceneTargets.get(i);
            String mode = sceneModes.get(i);
            List<String> sceneProductIds = new ArrayList<>();
            if (DesktopTables.Scenarios.MODE_BOTH.equals(mode)) {
                sceneProductIds.addAll(continuousIds);
                sceneProductIds.addAll(binaryIds);
            } else if (DesktopTables.Scenarios.MODE_CONTINUOUS.equals(mode)) {
                sceneProductIds.addAll(continuousIds);
            } else {
                sceneProductIds.addAll(binaryIds);
            }
            if (sceneProductIds.isEmpty()) {
                throw new IllegalArgumentException(text(
                        "Scenario has no enabled output products: ", "情景未启用任何输出产物：") + target.get("id"));
            }
            if (!sceneProductIds.equals(allProductIds)) {
                target.put("productIds", sceneProductIds);
            }
            scenes.add(target);
        }
        return map("schemaVersion", 1, "outputLayout", "species-first",
                "productDirectory", path(config, "outputDirectory").toString(), "outputDirectory", job.toString(),
                "scenarios", scenes, "models", models, "products", products, "outputScale", scale,
                "parallelism", config.getOrDefault("parallelism", 1), "memoryBudgetMiB", config.getOrDefault("memoryBudgetMiB", 768),
                "inputVerification", config.getOrDefault("inputVerification", "blocks"));
    }

    private static Map<String,Path> staticLayers(Map<String,Object> config) throws IOException {
        Map<String,Path> assigned = config.containsKey("staticDirectory")
                ? DesktopInputs.projectionRasters(path(config, "staticDirectory")) : Collections.emptyMap();
        Map<String,Path> result = new LinkedHashMap<>(assigned);
        if (!config.containsKey("environment")) return result;
        Path environment = path(config, "environment");
        if (!Files.isDirectory(environment)) return result;
        Map<String,Path> source = DesktopInputs.trainingRasters(environment);
        for (Object item : items(config.get("layers"))) {
            Map<String,Object> layer = Json.object(item);
            if (!Boolean.TRUE.equals(layer.get("shared"))) continue;
            String name = (String) layer.get("name");
            if (assigned.containsKey(name)) continue;
            Path raster = source.get(name);
            if (raster == null)
                throw new IOException(String.format(Locale.ROOT, text(
                        "Shared layer '%s' was not found in the training or static layer folder.",
                        "在训练目录或静态层目录中未找到共享图层「%s」。"), name));
            result.put(name, raster);
        }
        return result;
    }

    private Map<String,Object> project(Map<String,Object> request, Path run, Operation operation) throws Exception {
        Map<String,Object> report = check(request, run, operation);
        if (!Boolean.TRUE.equals(report.get("ok"))) {
            StringBuilder message = new StringBuilder(text("Projection preflight failed", "投影预检失败"));
            for (Object value : items(report.get("diagnostics"))) {
                message.append("\n").append(formatDiagnostic(Json.object(value)));
            }
            throw new IOException(message.toString());
        }
        Path file = requestFile(run, "projection", request);
        operation.job(path(request, "outputDirectory"));
        return command(operation, true, "matrix-project", file.toString());
    }

    private Map<String,Object> check(Map<String,Object> request, Path run, Operation operation) throws Exception {
        operation.clearJob();
        operation.check();
        operation.stage(text("Checking rasters, models, and resources", "正在检查栅格、模型和计算资源"));
        Path file = requestFile(run, "projection-preflight", request);
        return command(operation, false, "preflight", file.toString());
    }

    private Map<String,Object> command(Operation operation, boolean streaming, String name, String argument) throws Exception {
        operation.check();
        boolean stateless = "preflight".equals(name) || "model-import".equals(name);
        String executable = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows") ? "java.exe" : "java";
        Path java = Paths.get(System.getProperty("java.home"), "bin", executable);
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        List<String> arguments = new ArrayList<>(Arrays.asList(java.toString(), "-Djava.awt.headless=true",
                "-Dfile.encoding=UTF-8", "-Duser.language=" + display.getLanguage(), "-Duser.country=" + display.getCountry(),
                "-Ddensity.backend.stageEvents=true",
                JvmArguments.JVM_OPTION, "-jar", backendJar.getFileName().toString(),
                JvmArguments.encode(name), JvmArguments.encode(argument)));
        if (streaming) arguments.add(JvmArguments.encode("--progress-events"));
        Process process = new ProcessBuilder(arguments).directory(backendJar.getParent().toFile()).start();
        operation.attachProcess(process, stateless);
        Deque<String> stderr = new ArrayDeque<>();
        Thread errors = new Thread(() -> drainErrors(process, operation, stderr), "maxent-cli-stderr");
        errors.setDaemon(true);
        errors.start();
        Map<String,Object> envelope = null;
        try {
            try (BufferedReader output = reader(process.getInputStream())) {
                String line;
                while ((line = output.readLine()) != null) {
                    if (operation.cancelled && (stateless || operation.forceCancelled)) {
                        destroyProcessTree(process);
                        break;
                    }
                    if (line.trim().isEmpty()) continue;
                    Map<String,Object> row = Json.object(Json.parse(line));
                    if (row.containsKey("event")) operation.emit(row);
                    else envelope = row;
                }
            } catch (IOException streamClosed) {
                if (operation.cancelled || operation.forceCancelled)
                    throw new CancellationException(text("Job cancelled.", "作业已取消。"));
                throw streamClosed;
            }
            int exit;
            try {
                exit = process.waitFor();
            } catch (InterruptedException interrupted) {
                if (operation.cancelled || operation.forceCancelled)
                    throw new CancellationException(text("Job cancelled.", "作业已取消。"));
                throw interrupted;
            }
            errors.join(2000);
            if (exit == 3 || operation.cancelled || operation.forceCancelled)
                throw new CancellationException(text("Job cancelled.", "作业已取消。"));
            if (envelope == null) throw new IOException(text("The engine returned no result.", "计算引擎未返回结果。")
                    + "\n" + String.join("\n", stderr));
            Object result = envelope.get("result");
            if (exit == 0 && Boolean.TRUE.equals(envelope.get("ok")) || "preflight".equals(name) && result != null)
                return Json.object(result);
            Map<String,Object> error = object(envelope.get("error"));
            throw new IOException(String.valueOf(error.getOrDefault("message", text("Engine exit code ", "计算引擎退出代码 ") + exit)));
        } finally {
            operation.detachProcess(process);
            if (!stateless && (operation.cancelled || operation.forceCancelled) && operation.job != null) {
                try { writeCancelMarker(operation.job); }
                catch (IOException | RuntimeException ignored) { /* Best-effort durable cancel marker. */ }
            }
            if (process.isAlive()) {
                destroyProcessTree(process);
            }
        }
    }

    private static BufferedReader reader(java.io.InputStream stream) {
        return new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
    }

    private static void drainErrors(Process process, Operation operation, Deque<String> errors) {
        try (BufferedReader stderr = reader(process.getErrorStream())) {
            String line;
            while ((line = stderr.readLine()) != null) {
                if (errors.size() == 10) errors.removeFirst();
                errors.addLast(line);
                operation.emit(map("event", "log", "message", line));
            }
        } catch (IOException ignored) {
            // The CLI can close stderr during cancellation.
        }
    }

    private static Path requestFile(Path run, String purpose, Map<String,Object> request) throws IOException {
        Path file = run.resolve(purpose + ".json");
        FilesEx.writeJson(file, request);
        return file;
    }

    private static Object jsonValues(Object value) {
        if (value instanceof Path) return value.toString();
        if (value instanceof Map) {
            Map<String,Object> result = new LinkedHashMap<>();
            Json.object(value).forEach((key, item) -> result.put(key, jsonValues(item)));
            return result;
        }
        if (value instanceof List) {
            List<Object> result = new ArrayList<>();
            for (Object item : (List<?>) value) result.add(jsonValues(item));
            return result;
        }
        return value;
    }

    static Path path(Map<String,Object> value, String key) {
        Object item = value.get(key);
        if (item == null || item.toString().trim().isEmpty())
            throw new IllegalArgumentException(text("Missing path: ", "缺少路径：") + key);
        return Paths.get(item.toString()).toAbsolutePath().normalize();
    }

    static List<?> items(Object value) {
        return value == null ? Collections.emptyList() : (List<?>) value;
    }

    static Map<String,Object> object(Object value) {
        return value == null ? Collections.emptyMap() : Json.object(value);
    }

    static Map<String,Object> map(Object... pairs) {
        Map<String,Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }

    static String formatDiagnostic(Map<String,Object> diagnostic) {
        String code = String.valueOf(diagnostic.get("code"));
        Object scenario = diagnostic.get("scenario");
        Object layer = diagnostic.get("layer");
        String rawMessage = diagnostic.get("message") == null ? "" : String.valueOf(diagnostic.get("message"));
        switch (code) {
            case "MISSING_VARIABLE":
                return String.format(Locale.ROOT, text(
                        "Scenario '%1$s' is missing required variable '%2$s'.\nPlace a matching GeoTIFF, ASC, GRD, BIL, or MXE raster named '%2$s' in that scenario folder or in the Static layer folder.",
                        "情景「%1$s」缺少必需变量「%2$s」。\n请在该情景目录或「静态层目录」中放入同名的 GeoTIFF、ASC、GRD、BIL 或 MXE 栅格。"), scenario, layer);
            case "GRID_MISMATCH":
                return String.format(Locale.ROOT, text(
                        "Scenario '%1$s' layer '%2$s' does not align with reference layer '%3$s' (%4$s).\nReproject, resample, and snap '%2$s' to the exact CRS, resolution, dimensions, and bounds of '%3$s'.",
                        "情景「%1$s」中的图层「%2$s」与参考图层「%3$s」空间网格不一致（%4$s）。\n请将「%2$s」重投影、重采样并对齐到与「%3$s」完全一致的坐标系、分辨率、行列数与范围。"),
                        scenario, layer, diagnostic.get("referenceLayer"), diagnostic.get("differences"));
            case "LAYER_UNREADABLE":
                return String.format(Locale.ROOT, text(
                        "Scenario '%1$s' layer '%2$s' could not be read: %3$s\nVerify that the file is a valid single-band GeoTIFF, ASC, GRD, BIL, or MXE raster and specify CRS via 'Set CRS' if missing.",
                        "情景「%1$s」中的图层「%2$s」无法读取：%3$s\n请确认该文件是有效的单波段 GeoTIFF、ASC、GRD、BIL 或 MXE 栅格；若缺少坐标参考系，可通过「设置 CRS」补充。"),
                        scenario, layer, rawMessage);
            case "MEMORY_BUDGET":
                return text(
                        rawMessage + "\nIncrease 'Projection memory budget (MiB)' or reduce 'Projection parallelism' under Compute resources.",
                        "投影内存预算不足：" + rawMessage + "\n请在「计算资源」中调高「投影内存预算（MiB）」或降低「投影并行度」。");
            case "INSUFFICIENT_SPACE":
                return text(
                        rawMessage + "\nChoose an output folder on a drive with more free space, or reduce selected models, scenarios, or binary thresholds.",
                        "磁盘可用空间不足：" + rawMessage + "\n请选择剩余空间更充足的输出目录，或减少所选物种、情景或二值图数量。");
            case "OUTPUT_UNAVAILABLE":
                return text(
                        rawMessage + "\nChoose a writable output folder outside the scenario and static layer folders.",
                        "输出目录不可用：" + rawMessage + "\n请选择可写的输出目录，并确保不与预测情景或静态层目录重叠。");
            default:
                Object suggestion = diagnostic.get("suggestion");
                return suggestion == null ? rawMessage : rawMessage + "\n" + suggestion;
        }
    }

    private interface Work {
        Map<String,Object> perform(Operation operation) throws Exception;
    }

    private static final class Operation {
        final Consumer<Map<String,Object>> events;
        final Thread workerThread;
        volatile Path job;
        volatile Process activeProcess;
        volatile boolean activeStateless;
        volatile boolean cancelled;
        volatile boolean forceCancelled;

        Operation(Consumer<Map<String,Object>> events, Thread workerThread) {
            this.events = events;
            this.workerThread = workerThread;
        }
        void emit(Map<String,Object> event) { if (events != null) events.accept(event); }
        void stage(String message) { emit(map("event", "stage", "message", message)); }
        void clearJob() {
            job = null;
        }
        void job(Path path) {
            check();
            job = path;
            emit(map("event", "job", "jobDirectory", path.toString()));
        }
        void attachProcess(Process process, boolean stateless) {
            this.activeStateless = stateless;
            this.activeProcess = process;
            if ((cancelled && stateless) || forceCancelled) {
                destroyProcessTree(process);
            }
        }
        void detachProcess(Process process) {
            if (this.activeProcess == process) {
                this.activeProcess = null;
                this.activeStateless = false;
            }
        }
        void check() {
            if (cancelled || forceCancelled) throw new CancellationException(text("Job cancelled.", "作业已取消。"));
        }
    }
}
