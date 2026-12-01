package agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.security.ProtectionDomain;

/**
 * 动态 Agent：通过 Attach API 在运行中的 JVM 上加载，触发 agentmain。
 * 演示：retransformClasses 对「已加载类」重新跑 canRetransform transformer，
 * 验证「活动栈帧仍是旧字节码，新调用才看到新字节码」的规范语义。
 */
public class DynamicAgent {

    private static final String TARGET = "demo.Greeting";
    private static final String FROM = "Hello from v1";
    private static final String TO = "Hello from v2";

    public static void agentmain(String agentArgs, Instrumentation inst) {
        System.out.println("[DynamicAgent] agentmain entered, agentArgs=" + agentArgs);
        System.out.println("[DynamicAgent] thread=" + Thread.currentThread().getName()
                + " | contextClassLoader=" + Thread.currentThread().getContextClassLoader());
        PremainAgent.printCapabilities(inst);

        System.out.println("[DynamicAgent] BEFORE retransform: " + demo.Greeting.message());

        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                if (!"demo/Greeting".equals(className)) {
                    return null;
                }
                System.out.println("[DynamicTransformer] called | classBeingRedefined="
                        + (classBeingRedefined != null) + " | in=" + classfileBuffer.length);
                byte[] patched = ClassFilePatcher.replaceUtf8(classfileBuffer, FROM, TO);
                System.out.println("[DynamicTransformer] patched=" + (patched != null));
                return patched;
            }
        }, true); // canRetransform = true，这是 retransformClasses 生效的前提

        Class<?> target = null;
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (TARGET.equals(c.getName())) {
                target = c;
                break;
            }
        }
        if (target == null) {
            System.out.println("[DynamicAgent] target class not loaded yet, nothing to retransform.");
            return;
        }

        try {
            inst.retransformClasses(target);
            System.out.println("[DynamicAgent] retransformClasses OK for " + target.getName());
        } catch (UnmodifiableClassException e) {
            System.out.println("[DynamicAgent] UnmodifiableClassException: " + e.getMessage());
        } catch (Throwable t) {
            System.out.println("[DynamicAgent] retransform failed: " + t);
        }

        System.out.println("[DynamicAgent] AFTER retransform: " + demo.Greeting.message());
        demo.SizeTarget probe = new demo.SizeTarget(2, "dynamic", 64);
        System.out.println("[DynamicAgent] SizeTarget shallow size ~= " + inst.getObjectSize(probe) + " bytes");
        System.out.println("[DynamicAgent] allLoadedClasses now=" + inst.getAllLoadedClasses().length);
        System.out.println("[DynamicAgent] agentmain done.");
    }
}
