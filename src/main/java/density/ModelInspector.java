package density;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Package bridge to the exact legacy feature parser, without opening environmental grids. */
public final class ModelInspector {
    private ModelInspector() {}
    public static Map<String,Object> inspect(Path lambdas) throws IOException {
        if(!Files.isRegularFile(lambdas)) throw new IOException("Missing lambdas file: "+lambdas);
        List<String[]> rows=new ArrayList<String[]>();
        Map<String,Double> normalizers=new LinkedHashMap<String,Double>();
        Set<String> names=new HashSet<String>(Arrays.asList("linearPredictorNormalizer","densityNormalizer","numBackgroundPoints","entropy"));
        int lineNumber=0;
        for(String line:Files.readAllLines(lambdas,StandardCharsets.UTF_8)) {
            lineNumber++;
            String[] fields=line.split(",",-1);
            if(fields.length!=2 && fields.length!=4) throw new IOException("Malformed lambdas row "+lineNumber);
            for(int i=0;i<fields.length;i++) fields[i]=fields[i].trim();
            if(fields[0].length()==0) throw new IOException("Empty feature name at row "+lineNumber);
            double weight=finite(fields[1],lineNumber);
            if(names.contains(fields[0])) {
                if(fields.length!=2 || normalizers.put(fields[0],weight)!=null) throw new IOException("Duplicate or malformed normalizer: "+fields[0]);
            } else {
                if(fields.length!=4) throw new IOException("Feature range missing at row "+lineNumber);
                double min=finite(fields[2],lineNumber), max=finite(fields[3],lineNumber);
                if(max<min || (max==min && weight!=0)) throw new IOException("Invalid feature range at row "+lineNumber);
                rows.add(fields);
            }
        }
        if(rows.isEmpty() || !normalizers.keySet().containsAll(names)) throw new IOException("Empty model or missing normalizers");
        double count=normalizers.get("numBackgroundPoints");
        if(normalizers.get("densityNormalizer")<=0 || count<1 || count!=Math.rint(count) || normalizers.get("entropy")<0)
            throw new IOException("Invalid model normalizers");
        Project project=new Project(new Params());
        project.params.setOutputformat("raw");
        project.mapping=true; project.varmap=new HashMap();
        Grid[] grids;
        try { grids=project.projectGridForFile(lambdas.toString(),null,false); }
        catch(RuntimeException invalid) { throw new IOException("Malformed model: "+lambdas,invalid); }
        if(grids==null || grids.length==0 || !(grids[0] instanceof PredictionKernel)) throw new IOException("Could not parse model");
        String[] variableNames=((PredictionKernel)grids[0]).variableNames();
        for(String variable:variableNames) if(variable.length()==0 || variable.indexOf('\u0000')>=0) throw new IOException("Empty/invalid variable dependency");
        List<Object> features=new ArrayList<Object>();
        for(int i=0;i<project.allFeatures.size();i++) {
            Project.Pfeature f=project.allFeatures.get(i), base=f;
            if(f instanceof Project.ScaledGrid) base=((Project.ScaledGrid)f).g0;
            String[] row=rows.get(i);
            Map<String,Object> feature=new LinkedHashMap<String,Object>();
            feature.put("name",f.name); feature.put("weight",Double.valueOf(row[1]));
            feature.put("min",Double.valueOf(row[2])); feature.put("max",Double.valueOf(row[3]));
            String type=base.getClass().getSimpleName().replace("Grid", "").toLowerCase(Locale.ROOT);
            feature.put("type",type);
            if(base instanceof Project.BinaryGrid) feature.put("category",((Project.BinaryGrid)base).val);
            if(base instanceof Project.ThresholdGrid) feature.put("threshold",((Project.ThresholdGrid)base).val);
            features.add(feature);
        }
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        result.put("variables",Arrays.asList(variableNames)); result.put("features",features); result.put("normalizers",normalizers);
        return result;
    }
    private static double finite(String text,int row)throws IOException {
        try { double value=Double.parseDouble(text); if(Double.isNaN(value)||Double.isInfinite(value)) throw new NumberFormatException(); return value; }
        catch(NumberFormatException invalid) { throw new IOException("Invalid number at lambdas row "+row,invalid); }
    }
}
