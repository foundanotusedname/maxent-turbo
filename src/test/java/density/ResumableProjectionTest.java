package density;

import density.backend.*;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;

/** Small real raster fixtures for the independent backend projection contract. */
public final class ResumableProjectionTest {
    static int checks;
    static final String MODEL="x, 0.3, -1, 1\ny, -0.2, -2, 2\ncategory, 0, 0, 2\nunused, 0, 0, 1\nx^2, -0.5, 0, 1\nx*y, 0.4, -2, 2\n(category=1), 0.7, 0, 1\n(0.25<x), -0.3, 0, 1\n'x, 0.6, 0, 1\n`y, -0.15, -1, 1\nx^p, 0.2, -1, 1\nlinearPredictorNormalizer, 2.1\ndensityNormalizer, 3.2\nnumBackgroundPoints, 20\nentropy, 0.7\n";
    static final String[] NAMES={"x","y","category","unused"};
    static final float[][] VALUES={{-2,-.5f,0,.25f,.5f,1,1.5f,2,.75f}, {2,.25f,.5f,1,-2,1.5f,0,.75f,-.25f}, {0,1,2,1,3,0,1,2,1}, {0,-9999,0,0,0,0,2,0,0}};
    static Map<String,Object> map(Object... v){Map<String,Object> m=new LinkedHashMap<String,Object>(); for(int i=0;i<v.length;i+=2)m.put((String)v[i],v[i+1]);return m;}
    static Path text(Path p,String s)throws IOException{Files.write(p,s.getBytes(StandardCharsets.UTF_8));return p;}
    static void check(boolean b,String s){checks++;if(!b)throw new AssertionError(s);}
    interface Action{void run()throws Exception;}
    static void rejected(Action a)throws Exception{try{a.run();}catch(IOException|IllegalArgumentException e){checks++;return;}throw new AssertionError("Expected rejection");}
    @SuppressWarnings("unchecked")
    static Map<String,Object> run(Map<String,Object> r)throws Exception{
        Class<?> api;try{api=Class.forName("density.ResumableProjection");}catch(ClassNotFoundException e){throw new AssertionError("Resumable native projection API must exist",e);}
        try{return (Map<String,Object>)api.getMethod("run",Map.class).invoke(null,r);}catch(InvocationTargetException e){if(e.getCause() instanceof Exception)throw (Exception)e.getCause();throw (Error)e.getCause();}
    }
    static Map<String,Object> cleanup(Path p)throws Exception{
        try{return Json.object(Class.forName("density.ResumableProjection").getMethod("cleanup",Path.class).invoke(null,p));}catch(InvocationTargetException e){throw (Exception)e.getCause();}
    }
    static class Fixture{
        final Path root,bundle;final Map<String,Object> layers=map();
        Fixture(Path parent,String id)throws Exception{root=Files.createDirectory(parent.resolve(id));Path lambda=text(root.resolve("source.lambdas"),MODEL);text(root.resolve("source_omission.csv"),"Raw value,Corresponding cumulative value\n0.0001,0.1\n0.01,5\n0.1,50\n1,100\n");bundle=ModelBundle.importModel(lambda,root.resolve("bundle"),map("outputformat","raw"),map()).lambdas().getParent();for(int i=0;i<NAMES.length;i++)layers.put(NAMES[i],asc(root.resolve(NAMES[i]+".asc"),VALUES[i],3,3,0).toString());}
        Map<String,Object> request(String job,String format,List<Object> products){return map("schemaVersion",1,"model",bundle.toString(),"outputDirectory",root.resolve(job).toString(),"blockRows",1,"options",map("outputformat",format),"scenarios",Arrays.asList(map("id","current","layers",layers)),"products",products);}
    }
    static Path asc(Path file,float[] values,int rows,int cols,double x)throws IOException{StringBuilder s=new StringBuilder("ncols "+cols+"\nnrows "+rows+"\nxllcorner "+x+"\nyllcorner 0\ncellsize 1\nNODATA_value -9999\n");for(int i=0;i<values.length;i++)s.append(values[i]).append(i%cols==cols-1?'\n':' ');return text(file,s.toString());}
    static List<Object> products(String... kinds){List<Object> p=new ArrayList<Object>();for(String kind:kinds)p.add(map("id",kind,"kind",kind,"format","mxe"));return p;}
    static Path output(Map<String,Object> r,String scenario,String id,String format){return Paths.get((String)r.get("outputDirectory")).resolve("scenarios").resolve(scenario).resolve("products").resolve(id+"."+format);}
    static class Original extends Project{
        final Map<String,LazyGrid> sources=new LinkedHashMap<String,LazyGrid>();
        Original(Params p,Map<String,Object> layers)throws IOException{super(p);for(String name:NAMES)sources.put(name,new LazyGrid((String)layers.get(name)));}
        Grid newGrid(String name){return sources.get(name);}
        void finish()throws IOException{for(LazyGrid g:sources.values())g.close();if(priorDistribution instanceof LazyGrid)((LazyGrid)priorDistribution).close();}
    }
    static Params params(Map<String,Object> options){Params p=new Params();for(Map.Entry<String,Object> e:options.entrySet())p.setValue(e.getKey(),e.getValue().toString());return p;}
    static void compare(Fixture f,Map<String,Object> r)throws Exception {
        Map<String,Object> result=run(r);check("completed".equals(result.get("status")),"completed status");
        Map<String,Object> options=Json.object(r.get("options"));Original original=new Original(params(options),f.layers);
        Map<String,Object> scenario=Json.object(((List<?>)r.get("scenarios")).get(0));
        if(scenario.containsKey("prior"))original.priorDistribution=new LazyGrid((String)scenario.get("prior"));
        Grid[] expected=original.projectGridForFile(f.bundle.resolve("model.lambdas").toString(),null,true);
        LazyGrid[] actual={new LazyGrid(output(r,"current","continuous","mxe").toString()),new LazyGrid(output(r,"current","clamping","mxe").toString())};
        try {
            for(int row=0;row<3;row++)for(int col=0;col<3;col++) {
                boolean valid=expected[0].hasData(row,col);
                float prediction=valid?expected[0].eval(row,col):-9999;
                float difference=valid?expected[1].eval(row,col):-9999;
                for(int k=0;k<2;k++) {
                    check(valid==actual[k].hasData(row,col),"matching mask "+options+" kind="+k+" cell="+row+","+col);
                    if(valid)check(Float.floatToIntBits(k==0?prediction:difference)==Float.floatToIntBits(actual[k].eval(row,col)),"float bits "+options+" cell "+row+","+col);
                }
            }
        } finally {for(LazyGrid g:actual)g.close();original.finish();}
    }
    static void equivalence(Path dir)throws Exception{Fixture f=new Fixture(dir,"equivalence");for(String format:new String[]{"raw","logistic","cloglog","cumulative"})for(int flags=0;flags<16;flags++){Map<String,Object> r=f.request(format+flags,format,products("continuous","clamping"));Json.object(r.get("options")).putAll(map("doclamp",(flags&1)!=0,"minclamping",(flags&2)!=0,"fadebyclamping",(flags&4)!=0,"extrapolate",(flags&8)==0,"defaultprevalence",.23));compare(f,r);}Map<String,Object> prior=f.request("prior","logistic",products("continuous","clamping"));Path source=asc(f.root.resolve("prior.asc"),new float[]{.2f,.3f,.4f,.5f,-9999,.7f,.8f,1,0},3,3,0);Json.object(((List<?>)prior.get("scenarios")).get(0)).put("prior",source.toString());compare(f,prior);}
    static void binaryAndResume(Path dir)throws Exception{Fixture f=new Fixture(dir,"resume");Map<String,Object> reference=f.request("reference","raw",products("continuous"));run(reference);LazyGrid pred=new LazyGrid(output(reference,"current","continuous","mxe").toString());float threshold=pred.eval(0,0);pred.close();List<Object> selected=Arrays.<Object>asList(map("id","binary","kind","binary","format","mxe","threshold",(double)threshold,"thresholdScale","raw"));Map<String,Object> r=f.request("binary","raw",selected);r.remove("options");Map<String,Object> result=run(r);check("raw".equals(Json.object(result.get("effectiveOptions")).get("outputformat")),"bundle default preserved");LazyGrid binary=new LazyGrid(output(r,"current","binary","mxe").toString());try{check(binary.eval(0,0)==1,"equal threshold is one");check(binary.eval(0,1)==2,"binary missing is two");}finally{binary.close();}Path job=Paths.get((String)r.get("outputDirectory"));try(java.util.stream.Stream<Path> paths=Files.walk(job.resolve("scenarios"))){for(Iterator<Path> it=paths.iterator();it.hasNext();){Path p=it.next();check(!p.getFileName().toString().contains("continuous"),"only binary artifacts");if(p.toString().endsWith(".chunk"))check(Files.size(p)<=3,"binary checkpoints have only one byte per cell");}}String hash=FilesEx.sha256(output(r,"current","binary","mxe"));Map<String,Object> again=run(r);check(((Number)again.get("computedBlocks")).intValue()==0,"completed avoids recomputation");List<?> artifacts=(List<?>)again.get("artifacts");check(!artifacts.isEmpty(),"artifact inventory");Path first=job.resolve("scenarios/current/chunks/00000000/binary.chunk");Files.write(first,new byte[]{7,1,1});Files.delete(output(r,"current","binary","mxe"));Map<String,Object> repaired=run(r);check(((Number)repaired.get("computedBlocks")).intValue()==1,"corrupt block repaired");check(FilesEx.sha256(output(r,"current","binary","mxe")).equals(hash),"repair exact");cleanup(job);check("completed".equals(run(r).get("status")),"completed usable after cleanup");final Map<String,Object> changed=Json.object(Json.parse(Json.stringify(r)));changed.put("blockRows",2);rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(changed);}});text(Paths.get((String)f.layers.get("x")),new String(Files.readAllBytes(Paths.get((String)f.layers.get("x"))),StandardCharsets.UTF_8).replace("-2.0","-2.1"));rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(r);}});}
    static void validation(Path dir)throws Exception{final Fixture f=new Fixture(dir,"validation");final Map<String,Object> r=f.request("job","raw",products("continuous"));Map<String,Object> s=Json.object(((List<?>)r.get("scenarios")).get(0));s.put("id","CURRENT");r.put("scenarios",Arrays.asList(s,map("id","current","layers",f.layers)));rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(r);}});final Map<String,Object> bad=f.request("badtype","raw",products("continuous"));Json.object(bad.get("options")).put("doclamp","true");rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(bad);}});final Map<String,Object> unknown=f.request("unknown","raw",products("continuous"));Json.object(unknown.get("options")).put("typo",true);rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(unknown);}});final Map<String,Object> missing=f.request("missing","raw",products("continuous"));Map<String,Object> fewer=new LinkedHashMap<String,Object>(f.layers);fewer.remove("unused");Json.object(((List<?>)missing.get("scenarios")).get(0)).put("layers",fewer);rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(missing);}});final Map<String,Object> collision=f.request("collision","raw",Arrays.<Object>asList(map("id","a","kind","continuous","format","asc"),map("id","A","kind","clamping","format","asc")));rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(collision);}});final Map<String,Object> owned=f.request("unrelated","raw",products("continuous"));Path out=Files.createDirectory(Paths.get((String)owned.get("outputDirectory")));text(out.resolve("personal.txt"),"user file");rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(owned);}});check(Files.exists(out.resolve("personal.txt")),"unrelated file retained");final Map<String,Object> bounds=f.request("bounds","raw",products("continuous"));Path mismatch=asc(f.root.resolve("mismatch.asc"),VALUES[0],3,3,1);Map<String,Object> ls=new LinkedHashMap<String,Object>(f.layers);ls.put("x",mismatch.toString());Json.object(((List<?>)bounds.get("scenarios")).get(0)).put("layers",ls);rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(bounds);}});final Map<String,Object> tif=f.request("tif","raw",products("continuous"));Map<String,Object> tifs=new LinkedHashMap<String,Object>(f.layers);tifs.put("x",text(f.root.resolve("x.tif"),"not mxe").toString());Json.object(((List<?>)tif.get("scenarios")).get(0)).put("layers",tifs);rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(tif);}});}
    static void formatsAndScenarios(Path dir)throws Exception{Fixture f=new Fixture(dir,"formats");List<Object> p=new ArrayList<Object>();for(String format:new String[]{"asc","mxe","grd","bil"})p.add(map("id",format,"kind","continuous","format",format));Map<String,Object> r=f.request("job","raw",p);r.put("scenarios",Arrays.asList(map("id","future","layers",f.layers),map("id","current","layers",f.layers)));Map<String,Object> result=run(r);check(((List<?>)result.get("scenarios")).size()==2,"both scenarios");for(String scenario:new String[]{"future","current"})for(String format:new String[]{"asc","mxe","grd","bil"}){Path o=output(r,scenario,format,format);check(Files.exists(o),"selected native format");LazyGrid g=new LazyGrid(o.toString());try{check(g.hasData(0,0),"format readable");}finally{g.close();}if(format.equals("grd"))check(Files.exists(o.resolveSibling(format+".gri")),"GRD data sidecar");if(format.equals("bil"))check(Files.exists(o.resolveSibling(format+".hdr")),"BIL header sidecar");}Map<String,Object> future=f.request("future-only","raw",products("continuous"));future.put("scenarios",Arrays.asList(map("id","future","layers",f.layers)));run(future);check(!Files.exists(Paths.get((String)future.get("outputDirectory")).resolve("scenarios/current")),"future only");}
    static void cancellationAndLock(Path dir)throws Exception{Fixture f=new Fixture(dir,"cancel");final Map<String,Object> r=f.request("job","raw",products("continuous"));Path out=Files.createDirectory(Paths.get((String)r.get("outputDirectory")));text(out.resolve("request.json"),"{}");text(out.resolve("CANCEL"),"");Map<String,Object> cancelled=run(r);check("cancelled".equals(cancelled.get("status")),"cancel marker");check(!Files.exists(output(r,"current","continuous","mxe")),"no product before cancelled");Files.delete(out.resolve("CANCEL"));Thread.currentThread().interrupt();check("cancelled".equals(run(r).get("status")),"interrupt cancellation");Thread.interrupted();try(FileChannel channel=FileChannel.open(out.resolve(".projection.lock"),StandardOpenOption.WRITE,StandardOpenOption.CREATE);FileLock lock=channel.lock()){rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(r);}});}check("completed".equals(run(r).get("status")),"cancel resume");}
    static void inventoryAndHeader(Path dir)throws Exception {
        Fixture f=new Fixture(dir,"inventory");Map<String,Object> r=f.request("job","raw",products("continuous","clamping"));
        run(r);Path result=Paths.get((String)r.get("outputDirectory")).resolve("projection-result.json");
        Map<String,Object> complete=Json.read(result);((List<?>)complete.get("artifacts")).remove(1);FilesEx.writeJson(result,complete);
        Files.delete(output(r,"current","clamping","mxe"));Map<String,Object> recovered=run(r);
        check(Files.exists(output(r,"current","clamping","mxe")),"a truncated final inventory must not hide a missing selected product");
        check(((List<?>)recovered.get("artifacts")).size()==2,"complete selected artifact inventory restored");
        List<Object> product=Arrays.<Object>asList(map("id","binary","kind","binary","format","bil","threshold",.4,"thresholdScale","raw"));
        final Map<String,Object> nativeRequest=f.request("native","raw",product);
        Map<String,Object> nativeLayers=new LinkedHashMap<String,Object>(f.layers);
        Grid source=new Grid(new GridDimension(0,0,1,3,3),"x") {public boolean hasData(int r,int c){return true;}public float eval(int r,int c){return VALUES[0][r*3+c];}};
        Path bil=f.root.resolve("native.bil");new GridWriter(source,bil.toString()).writeAll();nativeLayers.put("x",bil.toString());
        Json.object(((List<?>)nativeRequest.get("scenarios")).get(0)).put("layers",nativeLayers);run(nativeRequest);
        Path header=bil.resolveSibling("native.hdr");String content=new String(Files.readAllBytes(header),StandardCharsets.UTF_8);
        text(header,content+"COMMENT changed-only-header\n");
        rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(nativeRequest);}});
    }
    static void nativeInputsAndCrs(Path dir)throws Exception {
        Fixture f=new Fixture(dir,"native-inputs");Map<String,Object> reference=f.request("reference","raw",products("continuous"));run(reference);
        String expected=FilesEx.sha256(output(reference,"current","continuous","mxe"));
        for(String format:new String[]{"mxe","grd","gri","bil"}) {
            Map<String,Object> layers=map();
            for(int i=0;i<NAMES.length;i++) {
                final int variable=i;Grid grid=new Grid(new GridDimension(0,0,1,3,3),NAMES[i]) {public boolean hasData(int r,int c){return VALUES[variable][r*3+c]!=-9999;}public float eval(int r,int c){return VALUES[variable][r*3+c];}};
                Path nativePath=f.root.resolve(format+"-"+NAMES[i]+"."+(format.equals("gri")?"grd":format));new GridWriter(grid,nativePath.toString()).writeAll();
                if(format.equals("gri"))nativePath=nativePath.resolveSibling(format+"-"+NAMES[i]+".gri");
                layers.put(NAMES[i],nativePath.toString());
            }
            Map<String,Object> request=f.request("input-"+format,"raw",products("continuous"));Json.object(((List<?>)request.get("scenarios")).get(0)).put("layers",layers);run(request);
            check(expected.equals(FilesEx.sha256(output(request,"current","continuous","mxe"))),"native input "+format+" exact predictions");
        }
        text(f.root.resolve("x.prj"),"EPSG:4326\n");Map<String,Object> known=f.request("known-crs","raw",products("continuous"));
        Json.object(((List<?>)known.get("scenarios")).get(0)).put("crs","EPSG:4326");Map<String,Object> result=run(known);
        check(((List<?>)result.get("artifacts")).size()==2,"CRS sidecar inventoried");check(Files.exists(output(known,"current","continuous","prj")),"CRS sidecar written");
        final Map<String,Object> wrong=f.request("wrong-crs","raw",products("continuous"));Json.object(((List<?>)wrong.get("scenarios")).get(0)).put("crs","EPSG:3857");
        rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(wrong);}});
        text(f.root.resolve("y.prj"),"EPSG:3857\n");final Map<String,Object> mismatch=f.request("mismatch-crs","raw",products("continuous"));
        rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(mismatch);}});
        final Map<String,Object> headerChanged=known;
        text(f.root.resolve("x.prj"),"EPSG:3857\n");
        rejected(new Action(){public void run()throws Exception{ResumableProjectionTest.run(headerChanged);}});
    }
    static void strongKill(Path dir)throws Exception {
        Fixture f=new Fixture(dir,"process");final int rows=192,cols=3;
        Map<String,Object> large=map();
        for(int variable=0;variable<NAMES.length;variable++) {float[] values=new float[rows*cols];for(int i=0;i<values.length;i++)values[i]=VALUES[variable][i%9];large.put(NAMES[variable],asc(f.root.resolve("large-"+NAMES[variable]+".asc"),values,rows,cols,0).toString());}
        Map<String,Object> request=f.request("killed","raw",Arrays.<Object>asList(map("id","binary","kind","binary","format","mxe","threshold",.2,"thresholdScale","raw")));
        Json.object(((List<?>)request.get("scenarios")).get(0)).put("layers",large);
        Path job=Files.createDirectory(Paths.get((String)request.get("outputDirectory"))),input=f.root.resolve("child.json");FilesEx.writeJson(input,request);
        Path log=f.root.resolve("child.log");String javaExecutable=Paths.get(System.getProperty("java.home"),"bin",System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")?"java.exe":"java").toString();
        Process process=new ProcessBuilder(javaExecutable,"-Djava.awt.headless=true","-cp",System.getProperty("java.class.path"),ResumableProjectionTest.class.getName(),"child",input.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        int committed=0;long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(45);
        try(WatchService watch=FileSystems.getDefault().newWatchService()) {
            job.register(watch,StandardWatchEventKinds.ENTRY_CREATE,StandardWatchEventKinds.ENTRY_MODIFY);
            while(process.isAlive()&&System.nanoTime()<deadline) {
                Path state=job.resolve("projection-state.json");
                if(Files.exists(state))try {committed=Json.object(Json.read(state).get("blocks")).size();}catch(IOException|IllegalArgumentException transientRead){}
                if(committed>0)break;
                WatchKey key=watch.poll(100,java.util.concurrent.TimeUnit.MILLISECONDS);if(key!=null){key.pollEvents();key.reset();}
            }
            check(committed>0,"child committed a block before termination; log="+new String(Files.readAllBytes(log),StandardCharsets.UTF_8));
            process.destroyForcibly();check(process.waitFor(15,java.util.concurrent.TimeUnit.SECONDS),"child process terminated");
        } finally {if(process.isAlive())process.destroyForcibly();}
        // Windows may take a few milliseconds after TerminateProcess to release the child's OS file lock.
        Path lockFile=job.resolve(".projection.lock");
        long lockDeadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while(Files.exists(lockFile)&&System.nanoTime()<lockDeadline) {
            try(FileChannel ch=FileChannel.open(lockFile,StandardOpenOption.WRITE,StandardOpenOption.CREATE)) {
                FileLock fl=ch.tryLock();
                if(fl!=null){fl.release();break;}
            } catch(IOException|OverlappingFileLockException ignored){}
            Thread.sleep(25);
        }
        Map<String,Object> resumed=run(request);check(((Number)resumed.get("reusedBlocks")).intValue()>0,"strong-kill checkpoint reuse");
        String resumedHash=FilesEx.sha256(output(request,"current","binary","mxe"));
        Map<String,Object> clean=Json.object(Json.parse(Json.stringify(request)));clean.put("outputDirectory",f.root.resolve("clean").toString());run(clean);
        check(resumedHash.equals(FilesEx.sha256(output(clean,"current","binary","mxe"))),"strong-kill resume equals clean native output");
    }
    static void threadInterruption(Path dir)throws Exception {
        for(int attempt=0;attempt<3;attempt++) {
            Fixture f=new Fixture(dir,"thread-"+attempt);final Map<String,Object> request=f.request("job","raw",products("continuous"));
            Map<String,Object> larger=map();
            for(int variable=0;variable<NAMES.length;variable++) {float[] values=new float[384];for(int i=0;i<values.length;i++)values[i]=VALUES[variable][i%9];larger.put(NAMES[variable],asc(f.root.resolve("rows-"+NAMES[variable]+".asc"),values,128,3,0).toString());}
            Json.object(((List<?>)request.get("scenarios")).get(0)).put("layers",larger);
            final java.util.concurrent.atomic.AtomicReference<Object> outcome=new java.util.concurrent.atomic.AtomicReference<Object>();
            final java.util.concurrent.atomic.AtomicBoolean flag=new java.util.concurrent.atomic.AtomicBoolean();
            Thread worker=new Thread(new Runnable(){public void run(){try{outcome.set(ResumableProjectionTest.run(request));}catch(Throwable error){outcome.set(error);}finally{flag.set(Thread.currentThread().isInterrupted());}}});
            Path job=Files.createDirectory(Paths.get((String)request.get("outputDirectory")));
            try(WatchService watch=FileSystems.getDefault().newWatchService()) {
                job.register(watch,StandardWatchEventKinds.ENTRY_CREATE,StandardWatchEventKinds.ENTRY_MODIFY);worker.start();
                int committed=0;long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                while(worker.isAlive()&&System.nanoTime()<deadline) {
                    Path state=job.resolve("projection-state.json");if(Files.exists(state))try{committed=Json.object(Json.read(state).get("blocks")).size();}catch(IOException|IllegalArgumentException transientRead){}
                    if(committed>0)break;WatchKey key=watch.poll(100,java.util.concurrent.TimeUnit.MILLISECONDS);if(key!=null){key.pollEvents();key.reset();}
                }
                check(committed>0&&committed<128,"thread interruption follows a committed block");worker.interrupt();worker.join(15000);
                check(!worker.isAlive(),"interrupted worker terminates");Object value=outcome.get();
                check(value instanceof java.util.concurrent.CancellationException || value instanceof Map&&"cancelled".equals(Json.object(value).get("status")),"interrupt must report cancellation, got "+value);
                check(flag.get(),"interrupt flag preserved");
                Map<String,Object> resumed=ResumableProjectionTest.run(request);check(((Number)resumed.get("reusedBlocks")).intValue()>0,"thread interruption resume reuses commits");
            } finally {if(worker.isAlive()){worker.interrupt();worker.join(15000);}}
        }
    }
    public static void main(String[] args)throws Exception {
        Utils.visible=false;Utils.warnings=false;Utils.interrupt=false;
        if(args.length==2&&args[0].equals("child")){run(Json.read(Paths.get(args[1])));return;}
        Path base=Paths.get("build/backend-projection").toAbsolutePath();Files.createDirectories(base);Path dir=Files.createTempDirectory(base,"tests-");
        if(args.length==1&&args[0].equals("interrupt")){threadInterruption(dir);System.out.println("ResumableProjectionTest interrupt: "+checks+" checks passed");return;}
        if(args.length==1&&args[0].equals("extended")){inventoryAndHeader(dir);nativeInputsAndCrs(dir);strongKill(dir);System.out.println("ResumableProjectionTest extended: "+checks+" checks passed");return;}
        Fixture first=new Fixture(dir,"first");run(first.request("job","raw",products("continuous")));equivalence(dir);binaryAndResume(dir);validation(dir);formatsAndScenarios(dir);cancellationAndLock(dir);inventoryAndHeader(dir);nativeInputsAndCrs(dir);strongKill(dir);threadInterruption(dir);
        System.out.println("ResumableProjectionTest: "+checks+" checks passed");
    }
}
