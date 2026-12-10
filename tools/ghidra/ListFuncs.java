// List non-library function names with entry points. Args: <outfile>
import ghidra.app.script.GhidraScript;
import ghidra.program.model.listing.*;
import java.io.*;
public class ListFuncs extends GhidraScript {
  public void run() throws Exception {
    PrintWriter pw = new PrintWriter(new FileWriter(getScriptArgs()[0]));
    for (Function f : currentProgram.getFunctionManager().getFunctions(true)) {
      String n = f.getName();
      if (f.isExternal() || f.isThunk() || n.startsWith("libusb_") || n.startsWith("FUN_") || n.startsWith("_Z") || n.startsWith("__")) continue;
      pw.println(f.getEntryPoint() + " " + n);
    }
    pw.close();
  }
}
