package agent;

import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;

/**
 * Attach 客户端：列出本机 JVM，attach 到指定 PID，加载动态 Agent，再 detach。
 * 用法：
 *   java -cp . agent.AttachLoader list
 *   java -cp . agent.AttachLoader load <pid> <agentJar绝对路径> [agentArgs]
 */
public class AttachLoader {
    public static void main(String[] args) throws Exception {
        if (args.length == 0 || "list".equals(args[0])) {
            System.out.println("[AttachLoader] available JVMs:");
            for (VirtualMachineDescriptor d : VirtualMachine.list()) {
                System.out.println("  pid=" + d.id() + " display=" + d.displayName());
            }
            return;
        }
        if ("load".equals(args[0])) {
            String pid = args[1];
            String agentJar = args[2];
            String opts = args.length > 3 ? args[3] : "attach-args";
            System.out.println("[AttachLoader] attach to pid=" + pid + " jar=" + agentJar);
            VirtualMachine vm = VirtualMachine.attach(pid);
            try {
                System.out.println("[AttachLoader] attached. system props: "
                        + "java.version=" + vm.getSystemProperties().getProperty("java.version"));
                vm.loadAgent(agentJar, opts);
                System.out.println("[AttachLoader] loadAgent returned.");
            } finally {
                vm.detach();
                System.out.println("[AttachLoader] detached.");
            }
            return;
        }
        System.out.println("usage: AttachLoader list | AttachLoader load <pid> <agentJar> [args]");
    }
}
