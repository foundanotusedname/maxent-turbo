package density.backend;

import java.io.PrintStream;
import java.nio.file.Paths;
import java.util.concurrent.CancellationException;

/** Internal independent JVM entry point. Public adapters use JobService instead. */
public final class JobWorker {
    private JobWorker() {}
    public static void main(String[] args) {
        int exit=1;
        try {
            args = JvmArguments.decode(args);
            boolean streaming = args.length == 3 && "--progress-events".equals(args[2]);
            if(args.length!=2 && !streaming) throw new IllegalArgumentException("Worker requires directory and generation");
            PrintStream output = System.out;
            if (streaming) System.setOut(System.err);
            exit=JobService.execute(Paths.get(args[0]).toAbsolutePath().normalize(),args[1],streaming ? event -> {
                MatrixProgress.write(output,event);
                if(output.checkError()) throw new CancellationException("Progress listener disconnected");
            } : null);
        } catch(Exception error) { error.printStackTrace(System.err); }
        System.exit(exit);
    }
}
