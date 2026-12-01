package demo;

/** 用于 Instrumentation.getObjectSize 的浅层对象大小测量。 */
public class SizeTarget {
    private int id;
    private long ts;
    private String name;
    private int[] data;

    public SizeTarget(int id, String name, int len) {
        this.id = id;
        this.ts = System.currentTimeMillis();
        this.name = name;
        this.data = new int[len];
    }

    public int sum() {
        int s = id;
        for (int v : data) s += v;
        return s;
    }
}
