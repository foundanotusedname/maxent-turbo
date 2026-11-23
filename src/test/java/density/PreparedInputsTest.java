package density;

import density.backend.FilesEx;
import density.backend.Json;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static density.ResumableProjectionTest.*;

/** Verify cached masks against actual projections and reject stale inputs. */
public final class PreparedInputsTest {
    private static Map<String,Object> scenario(Map<String,Object> request) {
        return Json.object(((java.util.List<?>) request.get("scenarios")).get(0));
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "prepared-inputs-test-");
        Fixture fixture = new Fixture(root, "environment");
        Path destination = root.resolve("prepared");
        Path layer = Paths.get((String) fixture.layers.get("unused"));
        String before = FilesEx.sha256(layer);
        Class<?> service;
        try { service = Class.forName("density.PreparedInputs"); }
        catch (ClassNotFoundException absent) { throw new AssertionError("Shared audited input set must exist", absent); }
        service.getMethod("prepare", Map.class).invoke(null,
                map("schemaVersion", 1, "outputDirectory", destination.toString(), "layers", fixture.layers));
        check(before.equals(FilesEx.sha256(layer)), "preparation must not modify inputs");
        check(Files.size(destination.resolve("valid.bits")) == 3, "one packed byte per row in this fixture");

        for (boolean extrapolate : new boolean[] {true, false}) {
            Map<String,Object> full = fixture.request("full-" + extrapolate, "cloglog", products("continuous", "clamping"));
            Map<String,Object> prepared = fixture.request("prepared-" + extrapolate, "cloglog", products("continuous", "clamping"));
            Json.object(full.get("options")).putAll(map("extrapolate", extrapolate, "minclamping", true, "fadebyclamping", true));
            prepared.put("options", full.get("options"));
            scenario(prepared).remove("layers");
            scenario(prepared).put("preparedInputs", destination.toString());
            scenario(prepared).put("inputVerification", extrapolate ? "metadata" : "sha256");
            Map<String,Object> result = run(prepared);
            run(full);
            check(((Number) result.get("missingCells")).longValue() == 1, "mask includes inactive layer NODATA");
            Map<String,Object> details = Json.object(((java.util.List<?>) result.get("scenarios")).get(0));
            check(((Number) details.get("numericLayers")).intValue() == (extrapolate ? 3 : 4), "include inactive extrapolation dependencies when required");
            for (String kind : Arrays.asList("continuous", "clamping"))
                check(FilesEx.sha256(output(full,"current",kind,"mxe")).equals(FilesEx.sha256(output(prepared,"current",kind,"mxe"))), "matching native bits for " + kind);
            check(((Number) run(prepared).get("computedBlocks")).longValue() == 0, "cached mask remains resumable");
        }

        Map<String,Object> wrong = fixture.request("wrong", "raw", products("continuous"));
        scenario(wrong).remove("layers");
        Map<String,Object> fewer = new LinkedHashMap<String,Object>(fixture.layers);
        fewer.remove("unused");
        Path incomplete = root.resolve("incomplete");
        service.getMethod("prepare", Map.class).invoke(null,
                map("schemaVersion",1,"outputDirectory",incomplete.toString(),"layers",fewer));
        scenario(wrong).put("preparedInputs", incomplete.toString());
        rejected(() -> run(wrong));

        Map<String,Object> stale = fixture.request("stale", "raw", products("continuous"));
        scenario(stale).remove("layers"); scenario(stale).put("preparedInputs", destination.toString());
        Path bitmask = destination.resolve("valid.bits");
        byte[] mask = Files.readAllBytes(bitmask);
        Files.write(bitmask, new byte[mask.length]);
        rejected(() -> run(stale));
        Files.write(bitmask, mask);
        // Preserve size and modification time to exercise the full content
        // verification path independently of the opt-in metadata checks.
        FileTime time = Files.getLastModifiedTime(layer);
        byte[] data = Files.readAllBytes(layer);
        for (int i = 0; i < data.length; i++) {
            if (data[i] == '9' && data[i+1] == '9' && data[i+2] == '9' && data[i+3] == '9') { data[i]='8'; break; }
        }
        Files.write(layer,data);
        Files.setLastModifiedTime(layer,time);
        rejected(() -> run(stale));
        Files.setLastModifiedTime(layer, FileTime.fromMillis(time.toMillis() + 5000));
        scenario(stale).put("inputVerification","metadata");
        rejected(() -> run(stale));
        System.out.println("PreparedInputsTest: exact native products, mask completeness, strict extrapolation, resume and stale-input rejection passed");
    }
}
