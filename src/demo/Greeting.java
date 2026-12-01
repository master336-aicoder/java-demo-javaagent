package demo;

/** 被增强的目标类：被 -javaagent 或动态 attach 修改字符串常量后输出会变化。 */
public final class Greeting {
    public static String message() {
        return "Hello from v1";
    }
}
