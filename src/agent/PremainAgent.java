package agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/**
 * 静态启动 Agent：通过 -javaagent 在 main 之前加载。
 * 演示：premain 签名、Manifest 能力开关、Instrumentation 能力探测、
 * ClassFileTransformer 回调参数、常量池改写、getObjectSize。
 */
public class PremainAgent {

    private static final String TARGET_INTERNAL = "demo/Greeting";
    private static final String FROM = "Hello from v1";
    private static final String TO = "Hello from v2";

    public static void premain(String agentArgs, Instrumentation inst) {
        System.out.println("[PremainAgent] agentArgs=" + agentArgs);
        printCapabilities(inst);

        // canRetransform=false：这个 transformer 只在首次类加载 / redefine 时生效
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                if (!TARGET_INTERNAL.equals(className)) {
                    return null;
                }
                System.out.println("[Transformer] className=" + className
                        + " | loader=" + loader
                        + " | redefining=" + (classBeingRedefined != null)
                        + " | inBuffer=" + classfileBuffer.length + " bytes");
                byte[] patched = ClassFilePatcher.replaceUtf8(classfileBuffer, FROM, TO);
                System.out.println("[Transformer] patched=" + (patched != null)
                        + (patched != null ? " | outBuffer=" + patched.length + " bytes" : ""));
                return patched; // null = 不修改
            }
        }, false);

        // getObjectSize：浅层大小，注意它不是对象图总大小
        demo.SizeTarget probe = new demo.SizeTarget(1, "probe", 16);
        System.out.println("[PremainAgent] SizeTarget shallow size ~= " + inst.getObjectSize(probe) + " bytes");
        System.out.println("[PremainAgent] allLoadedClasses=" + inst.getAllLoadedClasses().length + " (before main)");
        System.out.println("[PremainAgent] transformer registered.");
    }

    static void printCapabilities(Instrumentation inst) {
        System.out.println("[Capabilities] isRedefineClassesSupported=" + inst.isRedefineClassesSupported()
                + " | isRetransformClassesSupported=" + inst.isRetransformClassesSupported()
                + " | isNativeMethodPrefixSupported=" + inst.isNativeMethodPrefixSupported()
                + " | isModifiableClass(String)=" + inst.isModifiableClass(String.class));
    }
}
