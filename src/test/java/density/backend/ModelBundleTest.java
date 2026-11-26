package density.backend;

import density.Evaluate;
import density.ModelInspector;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/** Foundation contracts, invoked by the dependency-free build runner. */
public final class ModelBundleTest {
    private static int checks;
    interface Action { void run() throws Exception; }
    static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    static void rejected(Action action) throws Exception {
        try { action.run(); } catch (IllegalArgumentException | IOException expected) { checks++; return; }
        throw new AssertionError("Expected rejection");
    }
    static Map<String,Object> map(Object... values) {
        Map<String,Object> m=new LinkedHashMap<String,Object>();
        for(int i=0;i<values.length;i+=2) m.put((String)values[i],values[i+1]); return m;
    }
    static Path text(Path file,String value) throws IOException { Files.write(file,value.getBytes(StandardCharsets.UTF_8)); return file; }
    static String model() {
        return "v1, 0.4, 0, 10\nzero, 0, 0, 2\n(cat=2), 0.3, 0, 1\n'hinge, 0.2, 0, 10\nv1*other, 0.1, 0, 100\n"
            + "linearPredictorNormalizer, 0\ndensityNormalizer, 20\nnumBackgroundPoints, 50\nentropy, 2\n";
    }
    public static void main(String[] args) throws Exception {
        Class<?> json;
        try { json = Class.forName("density.backend.Json"); }
        catch (ClassNotFoundException e) { throw new AssertionError("Strict JSON API must exist", e); }
        Object value = json.getMethod("parse", String.class).invoke(null, "{\"z\":1,\"a\":\"雪\\n\"}");
        String canonical = (String) json.getMethod("stringify", Object.class).invoke(null, value);
        if (!"{\"a\":\"雪\\n\",\"z\":1}".equals(canonical)) throw new AssertionError(canonical);
        for (String invalid : new String[] {"{\"a\":1,\"a\":2}", "{} true", "[NaN]", "[1e999]", "[01]", "\"bad\ntext\"", "[1,]", "\"\\uD800\"", "\"\\uＦＦＦＦ\""}) {
            try { json.getMethod("parse", String.class).invoke(null, invalid); throw new AssertionError("Accepted " + invalid); }
            catch (java.lang.reflect.InvocationTargetException expected) {
                if (!(expected.getCause() instanceof IllegalArgumentException)) throw expected;
            }
        }
        try { Class.forName("density.backend.ModelBundle"); }
        catch (ClassNotFoundException e) { throw new AssertionError("Portable validated model bundles must exist", e); }
        Path base=Files.createDirectories(Paths.get("build/backend-foundation").toAbsolutePath());
        Path directory=Files.createTempDirectory(base,"contracts-");
        testPaths(directory);
        testBundles(directory);
        testTraining(directory);
        System.out.println("ModelBundleTest: " + checks + " checks passed");
    }
    static void testPaths(final Path dir) throws Exception {
        final Path root=Files.createDirectory(dir.resolve("inside"));
        check(FilesEx.resolveInside(root,"nested/file.json").startsWith(root),"nested path");
        for(final String bad:new String[]{"../escape","/escape","C:/escape","\\\\server\\share","a/../../escape","x:stream"})
            rejected(new Action(){public void run()throws Exception{FilesEx.resolveInside(root,bad);}});
        Path out=dir.resolve("outside"); Files.createDirectory(out);
        Path link=root.resolve("link");
        try {
            Files.createSymbolicLink(link,out);
            rejected(new Action(){public void run()throws Exception{FilesEx.resolveInside(root,"link/secret");}});
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException privilegeUnavailable) { /* Windows non-admin */ }
        Path json=root.resolve("atomic.json"); FilesEx.writeJson(json,map("雪",Arrays.asList(true,null,3)));
        check(Json.read(json).containsKey("雪"),"UTF8 atomic JSON");
        check(FilesEx.sha256(text(root.resolve("abc"),"abc")).equals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),"SHA256");
        rejected(new Action(){public void run(){Json.stringify(Double.NaN);}});
    }
    static void testBundles(final Path dir) throws Exception {
        final Path source=text(dir.resolve("source.lambdas"),model());
        String originalHash=FilesEx.sha256(source);
        Map<String,Object> inspection=ModelInspector.inspect(source);
        List<?> variables=(List<?>)inspection.get("variables");
        check(variables.equals(Arrays.asList("v1","zero","cat","hinge","other")),"complete dependency order: "+variables);
        check(((List<?>)inspection.get("features")).size()==5,"all feature metadata");
        ModelBundle bundle=ModelBundle.importModel(source,dir.resolve("bundle"),map("outputformat","cloglog"),map("note","portable"));
        ModelBundle duplicate=ModelBundle.importModel(source,dir.resolve("duplicate"),map("outputformat","cloglog"),map("note","portable"));
        check(bundle.manifest().get("modelId").equals(duplicate.manifest().get("modelId")),"stable model ID");
        bundle.manifest().clear(); check(bundle.manifest().containsKey("modelId"),"defensive manifest");
        Files.move(dir.resolve("bundle"),dir.resolve("moved"));
        bundle=ModelBundle.open(dir.resolve("moved"));
        Evaluate a=new Evaluate(source.toString()), b=new Evaluate(bundle.lambdas().toString());
        for(String variable:new String[]{"v1","zero","cat","hinge","other"}){a.setValue(variable,2);b.setValue(variable,2);}
        check(Double.doubleToLongBits(a.evaluate())==Double.doubleToLongBits(b.evaluate()),"moved evaluation equal");
        check(originalHash.equals(FilesEx.sha256(source)),"source unchanged");
        final Path moved=dir.resolve("moved");
        text(moved.resolve("model.lambdas"),model()+"v3, 0.1, 0, 1\n");
        rejected(new Action(){public void run()throws Exception{ModelBundle.open(moved);}});
        final Path dup=dir.resolve("duplicate");
        Map<String,Object> changed=Json.read(dup.resolve("model.json")); changed.put("engine","changed"); FilesEx.writeJson(dup.resolve("model.json"),changed);
        rejected(new Action(){public void run()throws Exception{ModelBundle.open(dup);}});
        for(final String bad:new String[]{"","v1, 1, 0, 1\n","v1, NaN, 0, 1\nlinearPredictorNormalizer,0\ndensityNormalizer,1\nnumBackgroundPoints,10\nentropy,1\n",model().replace("densityNormalizer, 20","densityNormalizer, 0")}) {
            final Path invalid=text(dir.resolve("invalid.lambdas"),bad);
            rejected(new Action(){public void run()throws Exception{ModelInspector.inspect(invalid);}});
        }
        rejected(new Action(){public void run()throws Exception{ModelBundle.importModel(source,dir.resolve("cumulative-missing"),map("outputformat","cumulative"),map());}});
        // Legacy omission tables can round distinct raw values to equal serialized values.
        text(dir.resolve("source_omission.csv"),"Raw value,Corresponding cumulative value\n0.01,1\n0.1,40\n0.1,41\n1,100\n");
        ModelBundle cumulative=ModelBundle.importModel(source,dir.resolve("cumulative"),map("outputformat","cumulative"),map());
        check(Files.exists(cumulative.lambdas().resolveSibling("model_omission.csv")),"omission preserved");
        Evaluate cum=new Evaluate(cumulative.lambdas().toString()); cum.getParams().setOutputformat("cumulative");
        // Evaluate's legacy factory loads cumulative tables only when constructed with cumulative params;
        // portable table existence and content are checked by ModelBundle.open.
        check(Json.object(cumulative.manifest().get("files")).containsKey("model_omission.csv"),"omission hashed");
        final Path forged=dir.resolve("forged");
        ModelBundle.importModel(source,forged,map(),map());
        Map<String,Object> forgedManifest=Json.read(forged.resolve("model.json"));
        Json.object(forgedManifest.get("files")).put("../escape",originalHash);
        resign(forged,forgedManifest);
        rejected(new Action(){public void run()throws Exception{ModelBundle.open(forged);}});
        Map<String,Object> inconsistent=cumulative.manifest(); inconsistent.put("variables",Arrays.asList("v1")); resign(forged,inconsistent);
        rejected(new Action(){public void run()throws Exception{ModelBundle.open(forged);}});
        final Path undeclared=dir.resolve("undeclared");
        ModelBundle.importModel(source,undeclared,map(),map());
        Map<String,Object> missingDeclaration=Json.read(undeclared.resolve("model.json"));
        Json.object(missingDeclaration.get("files")).remove("model_omission.csv"); resign(undeclared,missingDeclaration);
        rejected(new Action(){public void run()throws Exception{ModelBundle.open(undeclared);}});
        rejected(new Action(){public void run(){ModelBundle.validateDefaults(map("outputformat","raw","OutputFormat","logistic"));}});
        rejected(new Action(){public void run()throws Exception{ModelBundle.importModel(source,dir.resolve("bad-default"),map("samplesfile","x"),map());}});
        rejected(new Action(){public void run()throws Exception{ModelBundle.importModel(source,dir,map(),map());}});
    }
    static void testTraining(final Path dir)throws Exception {
        for(String kind:new String[]{"swd","raster"}) {
            Path output=dir.resolve("train-"+kind);
            Path samples=Paths.get("analysis/fixtures/samples-"+kind+".csv").toAbsolutePath();
            Path env=Paths.get(kind.equals("swd")?"analysis/fixtures/background.csv":"analysis/fixtures/layers").toAbsolutePath();
            String sampleHash=FilesEx.sha256(samples);
            Map<String,Object> options=map("maximumiterations",20,"threads",1,"replicates",2,
                    "setfeaturebeta",Arrays.asList("v1:0.5","v2:0.6"));
            if(kind.equals("swd")) options.put("responsecurves",true);
            Map<String,Object> result=TrainingService.train(map("samples",samples.toString(),"environment",env.toString(),"outputDirectory",output.toString(),"options",options));
            check("completed".equals(result.get("status")),"training completed "+kind);
            check(!((List<?>)result.get("models")).isEmpty(),"bundles produced "+kind);
            check(Files.exists(output.resolve("training.json")),"training provenance");
            Map<String,Object> provenance=Json.read(output.resolve("training.json"));
            check(((List<?>)provenance.get("command")).contains("-Xmx"+Runtime.getRuntime().maxMemory()),"training engine inherits worker heap cap");
            check(Boolean.FALSE.equals(Json.object(provenance.get("options")).get("cache")),"input cache disabled");
            check("0".equals(Json.stringify(provenance.get("exitCode"))),"exit recorded");
            check(((List<?>)provenance.get("command")).contains("setfeaturebeta=v1:0.5"),"per-feature regularization forwarded");
            check(((List<?>)result.get("models")).size()==2,"one bundle per replicate");
            if(kind.equals("swd")) {
                check(Boolean.TRUE.equals(Json.object(provenance.get("options")).get("responsecurves")),"requested diagnostics preserved");
            }
            check(sampleHash.equals(FilesEx.sha256(samples)),"sample unchanged");
            try(java.util.stream.Stream<Path> paths=Files.walk(output)) {
                check(!paths.anyMatch(p->p.toString().endsWith(".asc")||p.toString().endsWith(".mxe")||p.toString().endsWith(".bil")||p.toString().endsWith(".grd")),"no automatic prediction maps");
            }
        }
        final Path invalid=text(dir.resolve("bad-samples.csv"),"species,longitude,latitude\n");
        rejected(new Action(){public void run()throws Exception{TrainingService.train(map("samples",invalid.toString(),"environment",Paths.get("analysis/fixtures/layers").toAbsolutePath().toString(),"outputDirectory",dir.resolve("failed-training").toString()));}});
        for(final String option:new String[]{"outputdirectory","samplesfile","visible","logfile","nooutputgrids","s"})
            rejected(new Action(){public void run()throws Exception{TrainingService.train(map("samples",invalid.toString(),"environment",Paths.get("analysis/fixtures/layers").toAbsolutePath().toString(),"outputDirectory",dir.resolve("reserved-"+option).toString(),"options",map(option,"evil")));}});
        Path existing=Files.createDirectory(dir.resolve("owned-by-someone")); text(existing.resolve("sentinel"),"keep");
        final Map<String,Object> unsafe=map("samples",invalid.toString(),"environment",Paths.get("analysis/fixtures/layers").toAbsolutePath().toString(),"outputDirectory",existing.toString());
        rejected(new Action(){public void run()throws Exception{TrainingService.train(unsafe);}});
        check(!Files.exists(existing.resolve("training")),"unowned directory untouched");
        Path cancelled=Files.createDirectory(dir.resolve("cancelled")); text(cancelled.resolve("CANCEL"),"");
        try {
            TrainingService.train(map("samples",invalid.toString(),"environment",Paths.get("analysis/fixtures/layers").toAbsolutePath().toString(),"outputDirectory",cancelled.toString()));
            throw new AssertionError("Expected cancellation");
        } catch(java.util.concurrent.CancellationException expected) { checks++; }
        check("cancelled".equals(Json.read(cancelled.resolve("training-result.json")).get("status")),"cancellation persisted");
        Path bias=text(dir.resolve("bias.bil"),"fixture");
        Path header=text(dir.resolve("bias.hdr"),"original");
        Map<String,Object> oldIdentity=TrainingService.inputIdentity(bias);
        check(Json.object(oldIdentity.get("files")).keySet().stream().anyMatch("bias.hdr"::equalsIgnoreCase),
                "bias raster identity includes its header");
        text(header,"modified");
        check(!Json.stringify(oldIdentity).equals(Json.stringify(TrainingService.inputIdentity(bias))),"edited bias header changes identity");
        if (System.getProperty("os.name").startsWith("Windows")) {
            Path source=Paths.get("analysis/fixtures/samples-swd.csv").toAbsolutePath();
            List<String> rows=Files.readAllLines(source,StandardCharsets.UTF_8);
            List<String> mixed=new ArrayList<String>();
            mixed.add(rows.get(0));
            for (String species : Arrays.asList("a_good", "z<invalid"))
                for (String row : rows.subList(1, rows.size())) mixed.add(species+row.substring(row.indexOf(',')));
            final Path twoSpecies=dir.resolve("partial-species.csv");
            Files.write(twoSpecies,mixed,StandardCharsets.UTF_8);
            Path partial=dir.resolve("partial-training");
            rejected(() -> TrainingService.train(map("samples",twoSpecies.toString(),"environment",
                    Paths.get("analysis/fixtures/background.csv").toAbsolutePath().toString(),"outputDirectory",partial.toString(),
                    "options",map("threads",1,"maximumiterations",20))));
            check("failed".equals(Json.read(partial.resolve("training-result.json")).get("status")),"partial training failure not accepted");
        }
    }
    static void resign(Path directory,Map<String,Object> manifest)throws IOException {
        manifest.remove("modelId"); manifest.put("modelId",FilesEx.sha256(Json.stringify(manifest).getBytes(StandardCharsets.UTF_8)));
        FilesEx.writeJson(directory.resolve("model.json"),manifest);
    }
}
