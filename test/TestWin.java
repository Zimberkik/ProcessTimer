import java.lang.foreign.*;
import java.lang.invoke.*;
import static java.lang.foreign.ValueLayout.*;
import java.util.*;

public class TestWin {
    static final Arena A = Arena.ofShared();
    static final Linker L = Linker.nativeLinker();
    static final SymbolLookup U = SymbolLookup.libraryLookup("user32", A);
    static MethodHandle ENUM, VIS, TLEN, TEXT, PIDF;
    static MemorySegment STUB, TBUF = A.allocate(4096), PBUF = A.allocate(8);
    static List<String> OUT = new ArrayList<>();

    static int cb(MemorySegment h, MemorySegment lp) {
        try {
            int ig = (int) PIDF.invokeExact(h, PBUF);
            int pid = PBUF.get(JAVA_INT, 0);
            if (((int) VIS.invokeExact(h)) != 0) {
                int len = (int) TLEN.invokeExact(h);
                if (len > 0) {
                    if (len > 1023) len = 1023;
                    int got = (int) TEXT.invokeExact(h, TBUF, len + 1);
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < got; i++) sb.append((char) TBUF.get(JAVA_SHORT, (long) i * 2L));
                    String t = sb.toString().trim();
                    if (!t.isEmpty()) OUT.add(pid + " | " + t);
                }
            }
        } catch (Throwable e) { OUT.add("CB-ERR " + e); }
        return 1;
    }

    public static void main(String[] a) throws Throwable {
        ENUM = L.downcallHandle(U.find("EnumWindows").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        VIS  = L.downcallHandle(U.find("IsWindowVisible").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS));
        TLEN = L.downcallHandle(U.find("GetWindowTextLengthW").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS));
        TEXT = L.downcallHandle(U.find("GetWindowTextW").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
        PIDF = L.downcallHandle(U.find("GetWindowThreadProcessId").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        MethodHandle mh = MethodHandles.lookup().findStatic(TestWin.class, "cb",
                MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class));
        STUB = L.upcallStub(mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), A);

        int r = (int) ENUM.invokeExact(STUB, MemorySegment.NULL);
        System.out.println("EnumWindows=" + r + " найдено окон: " + OUT.size());
        for (String s : OUT) System.out.println("  " + s);

        System.out.println("--- имена exe через ProcessHandle ---");
        for (String s : OUT.subList(0, Math.min(15, OUT.size()))) {
            long pid = Long.parseLong(s.substring(0, s.indexOf(' ')));
            String cmd = ProcessHandle.of(pid).flatMap(p -> p.info().command()).orElse("<пусто>");
            System.out.println("  " + pid + " -> " + cmd);
        }
    }
}

