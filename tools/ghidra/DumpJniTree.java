// Decompile every JNI export plus callees (to a fixed depth) and write C to a file.
// Args: <outfile> [depth]
import ghidra.app.script.GhidraScript;
import ghidra.app.decompiler.*;
import ghidra.program.model.listing.*;
import ghidra.program.model.symbol.*;
import java.io.*;
import java.util.*;

public class DumpJniTree extends GhidraScript {
  public void run() throws Exception {
    String[] a = getScriptArgs();
    String out = a.length > 0 ? a[0] : "/tmp/jni_tree.c";
    int depth = a.length > 1 ? Integer.parseInt(a[1]) : 3;
    DecompInterface di = new DecompInterface();
    di.openProgram(currentProgram);
    PrintWriter pw = new PrintWriter(new FileWriter(out));

    pw.println("/* ==== IMPORTS ==== */");
    for (Symbol s : currentProgram.getSymbolTable().getExternalSymbols()) pw.println("// " + s.getName());

    Deque<Function> q = new ArrayDeque<>();
    Map<Function,Integer> lvl = new LinkedHashMap<>();
    for (Function f : currentProgram.getFunctionManager().getFunctions(true)) {
      if (f.getName().startsWith("Java_")) { q.add(f); lvl.put(f, 0); }
    }
    while (!q.isEmpty()) {
      Function f = q.poll();
      int d = lvl.get(f);
      if (d >= depth) continue;
      for (Function c : f.getCalledFunctions(monitor)) {
        if (c.isExternal() || c.isThunk() || lvl.containsKey(c)) continue;
        lvl.put(c, d + 1); q.add(c);
      }
    }
    for (Map.Entry<Function,Integer> e : lvl.entrySet()) {
      Function f = e.getKey();
      pw.println("\n/* ==== " + f.getName() + " @" + f.getEntryPoint() + " depth=" + e.getValue() + " ==== */");
      DecompileResults dr = di.decompileFunction(f, 120, monitor);
      pw.println(dr != null && dr.decompileCompleted() ? dr.getDecompiledFunction().getC() : "/* decompile failed */");
    }
    pw.close();
    println("wrote " + lvl.size() + " functions to " + out);
  }
}
