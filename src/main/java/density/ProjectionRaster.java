package density;

import density.backend.FilesEx;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Native header/content preflight; inference itself reads unmodified inputs through LazyGrid. */
final class ProjectionRaster {
    final Path path;
    final GridDimension dimension;
    final List<Path> files=new ArrayList<Path>();
    final Map<String,Object> hashes=new LinkedHashMap<String,Object>();
    final String crs;
    private final Path prj;
    private int nativeType;

    ProjectionRaster(Path source)throws IOException {
        this(source, true);
    }

    ProjectionRaster(Path source, boolean fullAudit)throws IOException {
        path=source.toAbsolutePath().normalize();
        if(!Files.isRegularFile(path)) throw new IOException("Missing native raster: "+path);
        String name=path.getFileName().toString(), lower=name.toLowerCase(Locale.ROOT);
        if(!lower.matches(".*\\.(asc|mxe|grd|gri|bil)"))throw new IOException("Unsupported native raster extension (no implicit TIFF/MXE conversion): "+path);
        GridDimension parsed;
        try {
            if(lower.endsWith(".asc")) {files.add(path);parsed=asc(fullAudit);}
            else if(lower.endsWith(".mxe")) {files.add(path);parsed=mxe(fullAudit);}
            else {
                Path header=Paths.get(GridIO.grdFile(path.toString())).toAbsolutePath().normalize(),data=Paths.get(GridIO.griFile(path.toString())).toAbsolutePath().normalize();
                files.add(header);files.add(data);parsed=lower.endsWith(".bil")?bil(header):grd(header);
                long length=(long)parsed.nrows*parsed.ncols*bytes(nativeType);
                if(Files.size(data)!=length)throw new IOException("Native raster data length differs from header: "+data);
            }
        } catch(IllegalArgumentException e) {throw new IOException("Invalid native raster/header: "+path,e);}
        dimension=parsed;validate(dimension);
        String root=name.substring(0,name.lastIndexOf('.'));
        Path lowerPrj=path.resolveSibling(root+".prj"),upperPrj=path.resolveSibling(root+".PRJ");
        prj=Files.exists(lowerPrj)?lowerPrj:Files.exists(upperPrj)?upperPrj:lowerPrj;
        if(Files.exists(prj)) {
            if(!Files.isRegularFile(prj) || Files.size(prj)>1048576)throw new IOException("Invalid/oversized CRS sidecar: "+prj);
            crs=normalizeCrs(new String(Files.readAllBytes(prj),StandardCharsets.UTF_8));
            if(crs.length()==0)throw new IOException("Empty CRS sidecar: "+prj);
            files.add(prj);
        } else crs=null;
        if(fullAudit) for(Path file:files) hashes.put(file.toString(),FilesEx.sha256(file));
    }
    static String normalizeCrs(String value) { return value.trim().replaceAll("\\s+"," "); }
    Map<String,Object> identity() {
        Map<String,Object> result=new LinkedHashMap<String,Object>();result.put("path",path.toString());result.put("files",new LinkedHashMap<String,Object>(hashes));result.put("crs",crs==null?"unknown":crs);return result;
    }
    void verify()throws IOException {
        if((crs!=null)!=Files.exists(prj))throw new IOException("CRS sidecar changed during projection: "+prj);
        for(Map.Entry<String,Object> hash:hashes.entrySet()) if(!FilesEx.sha256(Paths.get(hash.getKey())).equals(hash.getValue()))throw new IOException("Input changed during projection: "+hash.getKey());
    }
    private static int bytes(int type) {
        switch(type) {case Grid.SHORT:return 2;case Grid.BYTE:case Grid.UBYTE:return 1;case Grid.DOUBLE:return 8;default:return 4;}
    }
    private static void validate(GridDimension d)throws IOException {
        if(d.nrows<=0||d.ncols<=0||d.ncols>Integer.MAX_VALUE-8||!Double.isFinite(d.xllcorner)||!Double.isFinite(d.yllcorner)||!Double.isFinite(d.cellsize)||d.cellsize<=0||!Double.isFinite(d.xllcorner+d.ncols*d.cellsize)||!Double.isFinite(d.yllcorner+d.nrows*d.cellsize))throw new IOException("Invalid raster dimensions/bounds/resolution");
    }
    private GridDimension asc(boolean fullAudit)throws IOException {
        try(BufferedReader input=Files.newBufferedReader(path,StandardCharsets.US_ASCII)) {
            String[] names={"ncols","nrows","xllcorner","yllcorner","cellsize","nodata_value"};String[] values=new String[6];
            for(int i=0;i<6;i++) {
                String line=input.readLine();if(line==null || line.length()>4096)throw new IOException("Incomplete ASC header");String[] pair=line.trim().split("\\s+");
                if(pair.length!=2||!names[i].equals(pair[0].toLowerCase(Locale.ROOT)))throw new IOException("Unsupported ASC header field/order: "+line);
                values[i]=pair[1].replace(',','.');
            }
            GridDimension d=new GridDimension(Double.parseDouble(values[2]),Double.parseDouble(values[3]),Double.parseDouble(values[4]),Integer.parseInt(values[1]),Integer.parseInt(values[0]));validate(d);
            double nodata=Double.parseDouble(values[5]);if(!Double.isFinite(nodata)||!Float.isFinite((float)nodata))throw new IOException("Invalid ASC NODATA");
            // Use the native tokenizer so truncation/invalid tokens fail here, before legacy LazyGrid's fatal path.
            if(fullAudit) {
                MyScanner scanner=new MyScanner(input);
                for(long i=0,count=(long)d.nrows*d.ncols;i<count;i++) scanner.nextFloat();
            }
            return d;
        }
    }
    private GridDimension mxe(boolean fullAudit)throws IOException {
        try(ObjectInputStream input=LazyGrid.openMxe(Files.newInputStream(path))) {
            GridDimension d=new GridDimension(input);validate(d);input.readInt();nativeType=input.readInt();
            if(nativeType<0||nativeType>=Grid.typeName.length)throw new IOException("Unknown MXE storage type");
            if(fullAudit) {
                long remaining=(long)d.nrows*d.ncols*bytes(nativeType);byte[] buffer=new byte[65536];
                while(remaining>0){int count=input.read(buffer,0,(int)Math.min(remaining,buffer.length));if(count<0)throw new EOFException("Truncated MXE data");remaining-=count;}
                if(input.read()!=-1)throw new IOException("Unexpected MXE trailing data");
            }
            return d;
        }
    }
    private static List<String> headerLines(Path file)throws IOException {
        if(Files.size(file)>1048576)throw new IOException("Oversized raster header: "+file);
        return Files.readAllLines(file,StandardCharsets.US_ASCII);
    }
    private static String required(Map<String,String> values,String name)throws IOException {
        String value=values.get(name);if(value==null || value.length()==0)throw new IOException("Missing native header field: "+name);return value;
    }
    private GridDimension bil(Path header)throws IOException {
        Map<String,String> values=new HashMap<String,String>();
        for(String line:headerLines(header)){String[] pair=line.trim().split("\\s+");if(pair.length>=2)values.put(pair[0].toUpperCase(Locale.ROOT),pair[1]);}
        int rows=Integer.parseInt(required(values,"NROWS")),cols=Integer.parseInt(required(values,"NCOLS")),bands=Integer.parseInt(required(values,"NBANDS")),bits=Integer.parseInt(required(values,"NBITS"));
        double x=Double.parseDouble(required(values,"ULXMAP")),y=Double.parseDouble(required(values,"ULYMAP")),dx=Double.parseDouble(required(values,"XDIM")),dy=Double.parseDouble(required(values,"YDIM"));
        double nodata=Double.parseDouble(required(values,"NODATA"));
        if(bands!=1||dx!=dy||!Double.isFinite(nodata)||!Arrays.asList(8,16,32,64).contains(bits))throw new IOException("Unsupported BIL bands/resolution/type/NODATA");
        if(values.containsKey("BYTEORDER")&&!values.get("BYTEORDER").equalsIgnoreCase("I"))throw new IOException("Only native little-endian BIL is supported");
        if(values.containsKey("LAYOUT")&&!values.get("LAYOUT").equalsIgnoreCase("BIL"))throw new IOException("Only BIL layout is supported");
        for(String field:Arrays.asList("SKIPBYTES","BANDGAPBYTES"))if(values.containsKey(field)&&Long.parseLong(values.get(field))!=0)throw new IOException("Padded BIL input is unsupported");
        long rowBytes=(long)cols*bits/8;
        for(String field:Arrays.asList("BANDROWBYTES","TOTALROWBYTES"))if(values.containsKey(field)&&Long.parseLong(values.get(field))!=rowBytes)throw new IOException("Padded BIL rows are unsupported");
        String pixel=values.get("PIXELTYPE");if(pixel!=null&&!Arrays.asList("FLOAT","SIGNEDINT").contains(pixel))throw new IOException("Unsupported native BIL PIXELTYPE: "+pixel);
        nativeType=bits==8?Grid.BYTE:bits==16?Grid.SHORT:bits==64?Grid.DOUBLE:"FLOAT".equals(pixel)?Grid.FLOAT:Grid.INT;
        GridDimension d=new GridDimension(x-dx/2,y-dy*(rows-.5),dx,rows,cols);validate(d);return d;
    }
    private GridDimension grd(Path header)throws IOException {
        Map<String,String> values=new HashMap<String,String>();String section="";
        for(String line:headerLines(header)) {line=line.trim();if(line.startsWith("[")&&line.endsWith("]"))section=line.substring(1,line.length()-1).toLowerCase(Locale.ROOT);else {int eq=line.indexOf('=');if(eq>0)values.put(section+"/"+line.substring(0,eq).trim().toLowerCase(Locale.ROOT),line.substring(eq+1).trim());}}
        int cols=Integer.parseInt(alias(values,"columns","ncols")),rows=Integer.parseInt(alias(values,"rows","nrows"));
        double x=Double.parseDouble(alias(values,"minx","xmin")),xmax=Double.parseDouble(alias(values,"maxx","xmax")),y=Double.parseDouble(alias(values,"miny","ymin")),ymax=Double.parseDouble(alias(values,"maxy","ymax"));
        double dx=(xmax-x)/cols,dy=(ymax-y)/rows;
        if(Math.abs(dx-dy)>Math.abs(dx)*.000001)throw new IOException("Unequal native GRD x/y resolution");
        String type=required(values,"data/datatype").toUpperCase(Locale.ROOT);if(GridIO.GRDTypeNames.containsKey(type))type=(String)GridIO.GRDTypeNames.get(type);
        nativeType=-1;for(int i=0;i<Grid.typeName.length;i++)if(Grid.typeName[i].equals(type))nativeType=i;
        // GRDHeader maps INT1S through BYTE, its legacy unsigned-byte code; preserve that interpretation.
        if(nativeType<0)throw new IOException("Unsupported native GRD data type: "+type);
        double nodata=Double.parseDouble(required(values,"data/nodatavalue"));if(!Double.isFinite(nodata))throw new IOException("Invalid GRD NODATA");
        if(values.containsKey("data/byteorder")&&!Arrays.asList("little","lsbfirst","i").contains(values.get("data/byteorder").toLowerCase(Locale.ROOT)))throw new IOException("Only native little-endian GRD is supported");
        GridDimension d=new GridDimension(x,y,dx,rows,cols);validate(d);return d;
    }
    private static String alias(Map<String,String> values,String first,String second)throws IOException {String value=values.get("georeference/"+first);return value==null?required(values,"georeference/"+second):value;}
}
