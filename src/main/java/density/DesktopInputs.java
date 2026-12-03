package density;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static density.DesktopText.text;

/** Read-only input discovery with the same naming rules as the MaxEnt trainer. */
public final class DesktopInputs {
    private DesktopInputs() {}

    public static List<String> species(Path source) throws IOException {
        return new ArrayList<String>(speciesCounts(source).keySet());
    }

    public static Map<String,Integer> speciesCounts(Path source) throws IOException {
        requireCsv(source);
        Csv csv = new Csv(source.toString());
        try {
            if (csv.headers().length < SampleSet.necessaryFields)
                throw new IOException(text("The sample CSV must contain species, longitude, and latitude columns.",
                        "样点 CSV 必须包含物种、经度和纬度列。"));
            Map<String,Integer> result = new TreeMap<String,Integer>();
            String[] record;
            while ((record = csv.getRecord()) != null) {
                String name = SampleSet.sanitizeSpeciesName(record[SampleSet.speciesIndex]);
                if (!name.isEmpty()) {
                    Integer prev = result.get(name);
                    result.put(name, prev == null ? 1 : prev + 1);
                }
            }
            if (result.isEmpty())
                throw new IOException(text("The sample CSV contains no valid species names.", "样点 CSV 中没有有效的物种名称。"));
            return result;
        } finally {
            csv.close();
        }
    }

    public static List<String> trainingLayers(Path source) throws IOException {
        if (Files.isDirectory(source)) {
            List<String> names = new ArrayList<String>(rasters(source, Utils.inputFileTypes).keySet());
            names.sort(String::compareTo);
            if (names.isEmpty())
                throw new IOException(text("The training folder contains no ASC, MXE, GRD, or BIL layers.",
                        "训练目录中没有 ASC、MXE、GRD 或 BIL 图层。"));
            return names;
        }
        requireCsv(source);
        Csv csv = new Csv(source.toString());
        try {
            String[] headers = csv.headers();
            if (headers.length <= SampleSet.firstEnvVar)
                throw new IOException(text(
                        "The background SWD CSV must include environmental variables after the species, longitude, and latitude columns.",
                        "背景 SWD CSV 必须在物种、经度和纬度列之后包含环境变量列。"));
            List<String> names = Arrays.asList(Arrays.copyOfRange(headers, SampleSet.firstEnvVar, headers.length));
            Set<String> unique = new TreeSet<String>();
            for (String name : names) {
                if (name.isEmpty() || !unique.add(name))
                    throw new IOException(text("The background SWD CSV contains blank or duplicate environmental variable names.",
                            "背景 SWD CSV 中有空白或重复的环境变量名称。"));
            }
            return names;
        } finally {
            csv.close();
        }
    }

    public static Map<String, Path> trainingRasters(Path directory) throws IOException {
        return rasters(directory, Utils.inputFileTypes);
    }

    public static Map<String, Path> projectionRasters(Path directory) throws IOException {
        return rasters(directory, new String[] {".tif", ".tiff", ".mxe", ".asc", ".grd", ".bil"});
    }

    private static Map<String, Path> rasters(Path directory, String[] types) throws IOException {
        if (!Files.isDirectory(directory)) throw new IOException(text("Layer folder not found: ", "找不到图层目录：") + directory);
        Map<String, Path> result = new LinkedHashMap<String, Path>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                if (!Files.isRegularFile(entry)) continue;
                String fileName = entry.getFileName().toString();
                String lower = fileName.toLowerCase(Locale.ROOT);
                for (String type : types) {
                    if (!lower.endsWith(type)) continue;
                    String variable = fileName.substring(0, fileName.length() - type.length());
                    Path previous = result.put(variable, entry.toRealPath());
                    if (variable.isEmpty() || previous != null)
                        throw new IOException(String.format(Locale.ROOT, text(
                                "Blank or duplicate variable name '%s' in layer folder: %s",
                                "变量名称「%s」为空或重复。图层目录：%s"), variable, directory));
                    break;
                }
            }
        }
        return result;
    }

    private static void requireCsv(Path source) throws IOException {
        if (!Files.isRegularFile(source) || !source.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
            throw new IOException(text("Select an existing CSV file: ", "请选择现有的 CSV 文件：") + source);
    }
}
