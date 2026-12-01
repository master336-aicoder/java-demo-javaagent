package demo;

import java.lang.management.ManagementFactory;

/** 常驻应用：打印 PID，周期性调用 Greeting.message()，用于验证动态 attach 后行为变化。 */
public class BusinessApp {
    public static void main(String[] args) throws Exception {
        String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
        System.out.println("BUSINESS_PID=" + pid);
        System.out.println("APP_START=" + java.time.LocalDateTime.now());
        int loops = args.length > 0 ? Integer.parseInt(args[0]) : 30;
        for (int i = 1; i <= loops; i++) {
            System.out.println("APP_CALL_" + i + "=" + Greeting.message());
            Thread.sleep(1000L);
        }
        System.out.println("APP_END=" + java.time.LocalDateTime.now());
    }
}
