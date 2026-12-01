package agent;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 零依赖的 class 文件常量池修补器，用于教学演示 Instrumentation + ClassFileTransformer 的本质。
 *
 * <p>只做「等长 UTF8 常量替换」：finding "Hello from v1" -> "Hello from v2"，两者字节长度相同，
 * 因此无需重排常量池、无需修正长度字段，直接原地覆盖即可。真实生产环境请用 ASM / ByteBuddy /
 * Javassist 做任意字节码改写，本类仅用于把「改字节码」这件事拆到肉眼可读的粒度。</p>
 */
public final class ClassFilePatcher {

    private static final int MAGIC = 0xCAFEBABE;

    private ClassFilePatcher() {}

    /**
     * @return 替换后新的字节数组；若没有任何常量命中则返回 {@code null}（表示无需修改）。
     */
    public static byte[] replaceUtf8(byte[] classBytes, String from, String to) {
        byte[] fromBytes = from.getBytes(StandardCharsets.UTF_8);
        byte[] toBytes = to.getBytes(StandardCharsets.UTF_8);
        if (fromBytes.length != toBytes.length) {
            throw new IllegalArgumentException("本演示只支持等长替换: from=" + fromBytes.length + ", to=" + toBytes.length);
        }
        if (classBytes == null || classBytes.length < 10 || readInt(classBytes, 0) != MAGIC) {
            return null;
        }

        int cpCount = readU2(classBytes, 8);
        int pos = 10;
        byte[] out = Arrays.copyOf(classBytes, classBytes.length);
        int hits = 0;

        // 常量池下标从 1 开始，到 cpCount-1 结束
        for (int i = 1; i < cpCount; i++) {
            if (pos >= out.length) return null;
            int tag = out[pos] & 0xFF;
            switch (tag) {
                case 1: { // CONSTANT_Utf8: u2 length + bytes
                    int len = readU2(out, pos + 1);
                    int dataStart = pos + 3;
                    if (dataStart + len > out.length) return null;
                    if (len == fromBytes.length
                            && Arrays.equals(Arrays.copyOfRange(out, dataStart, dataStart + len), fromBytes)) {
                        System.arraycopy(toBytes, 0, out, dataStart, toBytes.length);
                        hits++;
                    }
                    pos = dataStart + len;
                    break;
                }
                case 3: case 4:                 // Integer, Float
                    pos += 5;
                    break;
                case 5: case 6:                 // Long, Double (占用两个槽位)
                    pos += 9;
                    i++;
                    break;
                case 7: case 8: case 16: case 19: case 20: // Class, String, MethodType, Module, Package
                    pos += 3;
                    break;
                case 9: case 10: case 11: case 12: case 17: case 18: // refs, NameAndType, Dynamic, InvokeDynamic
                    pos += 5;
                    break;
                case 15: // MethodHandle: u1 kind + u2 index
                    pos += 4;
                    break;
                default:
                    return null; // 未知 tag，放弃修改，保证不破坏 class
            }
        }
        return hits > 0 ? out : null;
    }

    private static int readU2(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }
}
