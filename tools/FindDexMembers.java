import java.io.File;
import java.util.Locale;

import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.instruction.ReferenceInstruction;
import org.jf.dexlib2.iface.reference.StringReference;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;

/** Lists DEX classes that define or reference diagnostic method names. */
public final class FindDexMembers {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: FindDexMembers <dex-directory> <text>");
            System.exit(2);
        }
        File directory = new File(args[0]);
        String wanted = args[1].toLowerCase(Locale.ROOT);
        File[] files = directory.listFiles((dir, name) -> name.endsWith(".dex"));
        if (files == null) {
            System.err.println("not a directory: " + directory);
            System.exit(2);
        }
        for (File file : files) {
            var dex = (DexBackedDexFile) DexFileFactory.loadDexFile(file, Opcodes.getDefault());
            boolean referenceHeaderPrinted = false;
            for (var method : dex.getMethodSection()) {
                if (!method.getName().toLowerCase(Locale.ROOT).contains(wanted)) continue;
                if (!referenceHeaderPrinted) {
                    System.out.println(file.getName() + " references:");
                    referenceHeaderPrinted = true;
                }
                System.out.println("  " + method.getDefiningClass() + "->" + method.getName()
                    + method.getParameterTypes() + method.getReturnType());
            }
            for (ClassDef classDef : dex.getClasses()) {
                boolean headerPrinted = false;
                for (Method method : classDef.getMethods()) {
                    if (!definesOrUses(method, wanted)) continue;
                    if (!headerPrinted) {
                        System.out.println(file.getName() + " " + classDef.getType());
                        headerPrinted = true;
                    }
                    System.out.println("  " + method.getName() + method.getParameters());
                }
            }
        }
    }

    private static boolean definesOrUses(Method method, String wanted) {
        if (method.getName().toLowerCase(Locale.ROOT).contains(wanted)) return true;
        if (method.getImplementation() == null) return false;
        for (var instruction : method.getImplementation().getInstructions()) {
            if (!(instruction instanceof ReferenceInstruction)) continue;
            var reference = ((ReferenceInstruction) instruction).getReference();
            if (!(reference instanceof StringReference)) continue;
            String value = ((StringReference) reference).getString();
            if (value.toLowerCase(Locale.ROOT).contains(wanted)) return true;
        }
        return false;
    }
}
