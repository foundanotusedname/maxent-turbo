package density.backend;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Keeps cumulative counts in step with the matrix tile journal. */
final class BinaryProductCounts {
    private final long[][] counts;

    BinaryProductCounts(MatrixRequest request, MatrixRequest.Scenario scenario, Path work, long committed) throws IOException {
        counts = new long[request.models.size()][scenario.products.size()];
        if (committed == 0) return;
        Object value = Json.read(checkpoint(work, committed)).get("counts");
        if (!(value instanceof List) || ((List<?>) value).size() != counts.length)
            throw new IOException("Invalid binary product counts at checkpoint " + committed);
        List<?> models = (List<?>) value;
        for (int m = 0; m < counts.length; m++) {
            Object row = models.get(m);
            if (!(row instanceof List) || ((List<?>) row).size() != counts[m].length)
                throw new IOException("Invalid binary product counts at checkpoint " + committed);
            for (int p = 0; p < counts[m].length; p++) {
                Object number = ((List<?>) row).get(p);
                try {
                    if (!(number instanceof BigDecimal)) throw new ArithmeticException();
                    counts[m][p] = ((BigDecimal) number).longValueExact();
                    if (counts[m][p] < 0) throw new ArithmeticException();
                } catch (ArithmeticException invalid) {
                    throw new IOException("Invalid suitable cell count at checkpoint " + committed, invalid);
                }
            }
        }
    }

    long[] model(int index) { return counts[index]; }

    void save(Path work, long committed) throws IOException {
        List<Object> models = new ArrayList<Object>(counts.length);
        for (long[] row : counts) {
            List<Long> products = new ArrayList<Long>(row.length);
            for (long count : row) products.add(count);
            models.add(products);
        }
        FilesEx.writeJson(checkpoint(work, committed), JobStore.map("counts", models));
    }

    void discard(Path work, long committed) throws IOException {
        if (committed > 0) Files.deleteIfExists(checkpoint(work, committed));
    }

    private static Path checkpoint(Path work, long committed) throws IOException {
        return FilesEx.resolveInside(work, "binary-counts-" + committed + ".json");
    }
}
