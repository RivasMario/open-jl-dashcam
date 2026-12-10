// Decompile functions whose names contain any of the given substrings; append C to a file.
// Args: <outfile> <substr> [substr...]
import ghidra.app.script.GhidraScript;
import ghidra.app.decompiler.*;
import ghidra.program.model.listing.*;
import java.io.*;

public class DecompByName extends GhidraScript {
  public void run() throws Exception {
    String[] a = getScriptArgs();
    PrintWriter pw = new PrintWriter(new FileWriter(a[0]));
    DecompInterface di = new DecompInterface();
    di.openProgram(currentProgram);
    int n = 0;
    for (Function f : currentProgram.getFunctionManager().getFunctions(true)) {
      boolean hit = false;
      for (int i = 1; i < a.length; i++) {
        String s = a[i];
        if (s.startsWith("@") ? f.getEntryPoint().toString().equalsIgnoreCase(s.substring(1)) : f.getName().contains(s)) hit = true;
      }
      if (!hit || f.isExternal() || f.isThunk()) continue;
      pw.println("\n/* ==== " + f.getName() + " @" + f.getEntryPoint() + " ==== */");
      DecompileResults dr = di.decompileFunction(f, 120, monitor);
      pw.println(dr != null && dr.decompileCompleted() ? dr.getDecompiledFunction().getC() : "/* decompile failed */");
      n++;
    }
    pw.close();
    println("wrote " + n + " functions to " + a[0]);
  }
}
