import java.lang.foreign.*;
import java.lang.invoke.*;
import static java.lang.foreign.ValueLayout.*;

/** Проверка мягкого закрытия: WM_CLOSE всем окнам процесса через FFM. */
public class TestClose {
    static final Arena A = Arena.ofShared();
    static final Linker L = Linker.nativeLinker();
    static final SymbolLookup U = SymbolLookup.libraryLookup("user32", A);
    static MethodHandle ENUM, VIS, PIDF, POST;
    static MemorySegment STUB, PBUF = A.allocate(8);
    static long target;

    static int cb(MemorySegment h, MemorySegment lp) {
        try {
            int ig = (int) PIDF.invokeExact(h, PBUF);
            int pid = PBUF.get(JAVA_INT, 0);
            if (pid == target && ((int) VIS.invokeExact(h)) != 0) {
                int r = (int) POST.invokeExact(h, 0x0010, MemorySegment.NULL, MemorySegment.NULL);
                System.out.println("WM_CLOSE -> hwnd " + h.address() + " res=" + r);
            }
        } catch (Throwable e) { System.out.println("CB-ERR " + e); }
        return 1;
    }

    public static void main(String[] a) throws Throwable {
        target = Long.parseLong(a[0]);
        ENUM = L.downcallHandle(U.find("EnumWindows").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        VIS  = L.downcallHandle(U.find("IsWindowVisible").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS));
        PIDF = L.downcallHandle(U.find("GetWindowThreadProcessId").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        POST = L.downcallHandle(U.find("PostMessageW").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
        MethodHandle mh = MethodHandles.lookup().findStatic(TestClose.class, "cb",
                MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class));
        STUB = L.upcallStub(mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), A);
        int r = (int) ENUM.invokeExact(STUB, MemorySegment.NULL);
        System.out.println("EnumWindows=" + r + " target=" + target);
    }
}
