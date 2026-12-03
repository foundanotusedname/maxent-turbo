package density.backend;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

/** File identities and commit helpers; callers own the containing directory. */
public final class FilesEx {
    private FilesEx() {}
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static String hex(byte[] value) {
        StringBuilder out=new StringBuilder(64);
        for(byte b:value) out.append(String.format(java.util.Locale.ROOT,"%02x", b & 255));
        return out.toString();
    }
    public static String sha256(Path path) throws IOException {
        return sha256(path, null);
    }

    public static String sha256(Path path, CancellationMonitor cancel) throws IOException {
        MessageDigest hash=digest(); byte[] buffer=new byte[65536];
        int chunks=0;
        try(InputStream in=Files.newInputStream(path)) {
            int n;
            while((n=in.read(buffer))!=-1) {
                hash.update(buffer,0,n);
                if(cancel!=null && (++chunks & 15)==0) cancel.check("Input audit");
            }
        }
        return hex(hash.digest());
    }
    public static String sha256(byte[] bytes) { return hex(digest().digest(bytes)); }
    public static Map<String,Object> readJson(Path path) throws IOException { return Json.read(path); }
    public static void writeJson(Path path,Object value) throws IOException {
        byte[] bytes=(Json.stringify(value)+"\n").getBytes(StandardCharsets.UTF_8);
        Path target=path.toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        Path temporary=Files.createTempFile(target.getParent(),".json-", ".tmp");
        try {
            Files.write(temporary,bytes);
            try(java.nio.channels.FileChannel file=java.nio.channels.FileChannel.open(temporary,StandardOpenOption.WRITE)) { file.force(true); }
            atomicMove(temporary,target);
        } finally { Files.deleteIfExists(temporary); }
    }
    public static void atomicMove(Path source,Path target) throws IOException {
        AccessDeniedException lastDenied=null;
        for(int attempt=0; attempt<10; attempt++) {
            try {
                Files.move(source,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch(AccessDeniedException denied) {
                lastDenied=denied;
                if(attempt==9) throw denied;
                try { Thread.sleep(20L * (attempt + 1)); }
                catch(InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw denied;
                }
            }
        }
        if(lastDenied!=null) throw lastDenied;
    }
    /** Resolve a portable relative path, rejecting traversal, alternate streams and symlink escape. */
    public static Path resolveInside(Path root,String relative) throws IOException {
        if(relative==null || relative.length()==0 || relative.indexOf(':')>=0 || relative.indexOf('\\')>=0 || relative.startsWith("/"))
            throw new IllegalArgumentException("Expected portable relative path: "+relative);
        Path rel=Paths.get(relative);
        if(rel.isAbsolute()) throw new IllegalArgumentException("Absolute path is forbidden: "+relative);
        for(Path part:rel) if(part.toString().equals("..") || part.toString().equals(".")) throw new IllegalArgumentException("Path traversal: "+relative);
        Path base=root.toAbsolutePath().normalize();
        Path target=base.resolve(rel).normalize();
        if(target.equals(base) || !target.startsWith(base)) throw new IllegalArgumentException("Path escapes directory: "+relative);
        Path anchor=base;
        while(anchor!=null && !Files.exists(anchor,LinkOption.NOFOLLOW_LINKS)) anchor=anchor.getParent();
        if(anchor==null) throw new IOException("No existing path ancestor: "+root);
        Path realBase=anchor.toRealPath().resolve(anchor.relativize(base)).normalize();
        Path cursor=base;
        for(Path part:rel) {
            cursor=cursor.resolve(part);
            if(Files.exists(cursor,LinkOption.NOFOLLOW_LINKS) && !cursor.toRealPath().startsWith(realBase))
                throw new IOException("Symlink escapes directory: "+relative);
        }
        return target;
    }
}
