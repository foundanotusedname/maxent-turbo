package density.backend;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Strict JSON and deterministic, sorted-key serialization using Java 8 only. */
public final class Json {
    private Json() {}
    public static Object parse(String source) {
        if (source == null) throw new IllegalArgumentException("JSON is null");
        Parser p = new Parser(source);
        Object value = p.value(0);
        p.space();
        if (p.pos != source.length()) throw p.error("Trailing input");
        return value;
    }
    @SuppressWarnings("unchecked")
    public static Map<String,Object> object(Object value) {
        if (!(value instanceof Map)) throw new IllegalArgumentException("Expected JSON object");
        for (Object key : ((Map<?,?>) value).keySet())
            if (!(key instanceof String)) throw new IllegalArgumentException("Object keys must be strings");
        return (Map<String,Object>) value;
    }
    public static Map<String,Object> read(Path path) throws IOException {
        try {
            String source = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString();
            return object(parse(source));
        } catch (CharacterCodingException e) { throw new IOException("Invalid UTF-8: " + path, e); }
    }
    public static String stringify(Object value) {
        StringBuilder out = new StringBuilder();
        append(out, value, 0);
        return out.toString();
    }
    private static void append(StringBuilder out, Object value, int depth) {
        if (depth > 256) throw new IllegalArgumentException("JSON nesting exceeds 256");
        if (value == null) out.append("null");
        else if (value instanceof String) quote(out, (String)value);
        else if (value instanceof Boolean) out.append(value);
        else if (value instanceof Number) {
            if (value instanceof Double || value instanceof Float) {
                double n = ((Number)value).doubleValue();
                if (Double.isNaN(n) || Double.isInfinite(n)) throw new IllegalArgumentException("Non-finite JSON number");
            }
            try {
                BigDecimal decimal = new BigDecimal(value.toString()).stripTrailingZeros();
                out.append(decimal.signum() == 0 ? "0" : decimal.toString());
            } catch (NumberFormatException e) { throw new IllegalArgumentException("Invalid JSON number", e); }
        } else if (value instanceof Map) {
            Map<String,Object> map = object(value);
            List<String> keys = new ArrayList<String>(map.keySet());
            Collections.sort(keys);
            out.append('{'); boolean first = true;
            for (String key : keys) {
                if (!first) out.append(','); first=false;
                quote(out,key); out.append(':'); append(out,map.get(key),depth+1);
            }
            out.append('}');
        } else if (value instanceof Iterable) {
            out.append('['); boolean first=true;
            for (Object item : (Iterable<?>) value) {
                if (!first) out.append(','); first=false;
                append(out,item,depth+1);
            }
            out.append(']');
        } else throw new IllegalArgumentException("Unsupported JSON value: " + value.getClass().getName());
    }
    private static void quote(StringBuilder out, String source) {
        out.append('"');
        for (int i=0; i<source.length(); i++) {
            char c=source.charAt(i);
            if (c=='"' || c=='\\') out.append('\\').append(c);
            else if (c=='\b') out.append("\\b");
            else if (c=='\f') out.append("\\f");
            else if (c=='\n') out.append("\\n");
            else if (c=='\r') out.append("\\r");
            else if (c=='\t') out.append("\\t");
            else if (c<32) out.append(String.format(java.util.Locale.ROOT,"\\u%04x",(int)c));
            else if (Character.isHighSurrogate(c)) {
                if (i+1>=source.length() || !Character.isLowSurrogate(source.charAt(i+1))) throw new IllegalArgumentException("Unpaired surrogate");
                out.append(c).append(source.charAt(++i));
            } else if (Character.isLowSurrogate(c)) throw new IllegalArgumentException("Unpaired surrogate");
            else out.append(c);
        }
        out.append('"');
    }
    private static final class Parser {
        final String source; int pos;
        Parser(String source) { this.source=source; }
        IllegalArgumentException error(String message) { return new IllegalArgumentException(message + " at character " + pos); }
        void space() { while (pos<source.length() && " \r\n\t".indexOf(source.charAt(pos))>=0) pos++; }
        boolean take(char c) { if (pos<source.length() && source.charAt(pos)==c) { pos++; return true; } return false; }
        void need(char c) { if (!take(c)) throw error("Expected '"+c+"'"); }
        Object value(int depth) {
            if (depth>256) throw error("JSON nesting exceeds 256");
            space(); if (pos>=source.length()) throw error("Missing JSON value");
            char c=source.charAt(pos);
            if (c=='"') return string();
            if (c=='{') {
                pos++; space(); Map<String,Object> map=new LinkedHashMap<String,Object>();
                if (take('}')) return map;
                do {
                    space(); if (pos>=source.length() || source.charAt(pos)!='"') throw error("Expected object key");
                    String key=string(); space(); need(':');
                    if (map.containsKey(key)) throw error("Duplicate object key: "+key);
                    map.put(key,value(depth+1)); space();
                    if (take('}')) return map;
                    need(',');
                } while (true);
            }
            if (c=='[') {
                pos++; space(); List<Object> values=new ArrayList<Object>();
                if (take(']')) return values;
                do { values.add(value(depth+1)); space(); if (take(']')) return values; need(','); } while(true);
            }
            for (String token : new String[] {"true","false","null"}) {
                if (source.startsWith(token,pos)) { pos+=token.length(); return token.equals("null") ? null : Boolean.valueOf(token); }
            }
            int start=pos;
            take('-');
            if (!take('0')) { if (pos>=source.length() || source.charAt(pos)<'1' || source.charAt(pos)>'9') throw error("Invalid number"); digits(); }
            if (take('.')) { int n=pos; digits(); if (pos==n) throw error("Missing fractional digits"); }
            if (take('e') || take('E')) { if (!take('+')) take('-'); int n=pos; digits(); if(pos==n) throw error("Missing exponent digits"); }
            String number=source.substring(start,pos);
            try {
                BigDecimal n=new BigDecimal(number);
                if (Double.isInfinite(n.doubleValue())) throw error("Non-finite number");
                return n;
            } catch (NumberFormatException e) { throw error("Invalid number"); }
        }
        void digits() { while (pos<source.length() && source.charAt(pos)>='0' && source.charAt(pos)<='9') pos++; }
        String string() {
            need('"'); StringBuilder out=new StringBuilder();
            while (pos<source.length()) {
                char c=source.charAt(pos++);
                if(c=='"') {
                    for(int i=0;i<out.length();i++) {
                        char a=out.charAt(i);
                        if(Character.isHighSurrogate(a)) { if(++i>=out.length() || !Character.isLowSurrogate(out.charAt(i))) throw error("Unpaired surrogate"); }
                        else if(Character.isLowSurrogate(a)) throw error("Unpaired surrogate");
                    }
                    return out.toString();
                }
                if(c<32) throw error("Unescaped control character");
                if(c=='\\') {
                    if(pos>=source.length()) throw error("Incomplete escape");
                    c=source.charAt(pos++);
                    if(c=='"' || c=='\\' || c=='/') out.append(c);
                    else if(c=='b') out.append('\b'); else if(c=='f') out.append('\f'); else if(c=='n') out.append('\n');
                    else if(c=='r') out.append('\r'); else if(c=='t') out.append('\t');
                    else if(c=='u') {
                        if(pos+4>source.length()) throw error("Incomplete Unicode escape");
                        int n=0; for(int i=0;i<4;i++) {
                            char h=source.charAt(pos++);
                            int d=h>='0'&&h<='9' ? h-'0' : h>='a'&&h<='f' ? h-'a'+10 : h>='A'&&h<='F' ? h-'A'+10 : -1;
                            if(d<0) throw error("Invalid Unicode escape"); n=n*16+d;
                        }
                        out.append((char)n);
                    } else throw error("Invalid escape");
                } else out.append(c);
            }
            throw error("Unterminated string");
        }
    }
}
