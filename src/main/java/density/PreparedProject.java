package density;

import density.backend.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;

/** Compatibility writer for single projected rasters from a prepared input set. */
final class PreparedProject extends Project implements AutoCloseable {
    private final PreparedInputs inputs;
    private final PreparedInputs.MaskReader mask;
    private final Map<String,LazyGrid> readers = new LinkedHashMap<String,LazyGrid>();

    private PreparedProject(Params params, PreparedInputs inputs) throws IOException {
        super(params);
        this.inputs = inputs;
        mask = inputs.maskReader();
    }

    @Override boolean inputsHaveData(Grid[] grids, int row, int column) {
        return present(row, column);
    }

    private boolean present(int row, int column) {
        try { return mask.present(row, column); }
        catch (IOException error) { throw new UncheckedIOException(error); }
    }

    @Override Grid newGrid(final String name) throws IOException {
        final ProjectionRaster source = inputs.rasters.get(name);
        if (source == null) throw new IOException("Missing prepared layer: " + name);
        return new Grid(inputs.dimension, name) {
            private LazyGrid reader;
            private float[] values;
            private int loadedRow = -1;

            public boolean hasData(int row, int col) { return present(row, col); }
            public float eval(int row, int col) {
                try {
                    if (reader == null) {
                        reader = new LazyGrid(source.path.toString());
                        readers.put(name, reader);
                    }
                    if (row != loadedRow) {
                        values = reader.rowValues(row);
                        loadedRow = row;
                    }
                    return values[col];
                } catch (IOException error) { throw new UncheckedIOException(error); }
            }
        };
    }

    @Override public void close() throws IOException {
        IOException failure = null;
        for (LazyGrid reader : readers.values()) try { reader.close(); }
        catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        try { mask.close(); }
        catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        if (failure != null) throw failure;
    }

    static void cli(String[] args) throws IOException {
        Path model = Paths.get(args[1]).toAbsolutePath();
        Path output = Paths.get(args[3]).toAbsolutePath().normalize();
        String lower = output.getFileName().toString().toLowerCase(Locale.ROOT);
        String suffix = lower.endsWith(".asc") ? ".asc" : lower.endsWith(".mxe") ? ".mxe" : null;
        if (suffix == null) throw new IllegalArgumentException("Prepared compatibility projection requires .asc or .mxe output");
        Params params = new Params();
        params.setValue("visible", "false");
        for (int i = 5; i < args.length; i++)
            if (!params.parseParam(args[i])) throw new IllegalArgumentException("Invalid projection option: " + args[i]);
        params.setValue("visible", "false");
        Utils.applyStaticParams(params);
        Set<String> required = new LinkedHashSet<String>();
        for (Object name : (List<?>) ModelInspector.inspect(model).get("variables")) required.add((String) name);
        PreparedInputs prepared = PreparedInputs.open(Paths.get(args[2]), args[4], required);
        boolean clamp = params.isWriteclampgrid();
        String name = output.getFileName().toString();
        Path clampOutput = clamp ? output.resolveSibling(name.substring(0, name.length()-4) + "_clamping" + suffix) : null;
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS) || (clamp && Files.exists(clampOutput, LinkOption.NOFOLLOW_LINKS)))
            throw new IOException("Output already exists");
        Files.createDirectories(output.getParent());
        Path parent = output.getParent().toRealPath();
        if (parent.startsWith(prepared.directory)) throw new IOException("Output must be outside the prepared input directory");
        Path temporary = Files.createTempFile(parent, ".prediction-", suffix);
        Path temporaryClamp = null;
        try (PreparedProject project = new PreparedProject(params, prepared)) {
            if (clamp) temporaryClamp = Files.createTempFile(parent, ".clamping-", suffix);
            Grid[] grids = project.projectGridForFile(model.toString(), null, clamp);
            String[] filenames = clamp ? new String[] {temporary.toString(), temporaryClamp.toString()}
                    : new String[] {temporary.toString()};
            GridWriter.writeGrids(grids, filenames, params.cumulative());
            if (Utils.interrupt || Files.size(temporary)==0 || (clamp && Files.size(temporaryClamp)==0))
                throw new IOException("Projection did not finish writing");
            prepared.verifyCurrent();
            Files.move(temporary, output);
            if (clamp) Files.move(temporaryClamp, clampOutput);
            List<String> opened = new ArrayList<String>(project.readers.keySet());
            Collections.sort(opened);
            Map<String,Object> result = new LinkedHashMap<String,Object>();
            result.put("cacheId", prepared.cacheId);
            result.put("inputVerification", prepared.verification);
            result.put("numericLayers", opened);
            result.put("maskLayers", prepared.rasters.size());
            result.put("output", output.toString());
            System.out.println(Json.stringify(result));
        } catch (UncheckedIOException error) { throw error.getCause(); }
        finally { Files.deleteIfExists(temporary); if (temporaryClamp!=null) Files.deleteIfExists(temporaryClamp); }
    }
}
