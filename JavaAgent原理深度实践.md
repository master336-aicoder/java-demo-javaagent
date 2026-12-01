# Java Agent 深度实践：从 JVMTI 底层到生产级字节码增强

> 本文目标：把 Java Agent 讲透——它"是什么"、规范"怎么规定"、JVM 内部"如何实现"、代码"怎么写"、生产"怎么用才不出事"。所有示例代码均给出可复现命令与**真实运行输出**，并在本地 JDK 21.0.2（Windows）与 192.168.1.11（麒麟 V10 + JDK 21.0.2）双环境验证。

## 目录

- [0. 阅读地图与验证环境](#0-阅读地图与验证环境)
- [1. 一句话本质：Java Agent 到底是什么](#1-一句话本质java-agent-到底是什么)
- [2. 规范层：java.lang.instrument 与 JAR Manifest](#2-规范层javalanginstrument-与-jar-manifest)
- [3. 原理层：JVMTI、JPLIS 与两条加载路径](#3-原理层jvmtijplis-与两条加载路径)
- [4. 核心能力：Instrumentation API 逐项拆解](#4-核心能力instrumentation-api-逐项拆解)
- [5. 字节码增强的本质：一次常量池改写](#5-字节码增强的本质一次常量池改写)
- [6. 动手实践：完整 demo 逐行讲解](#6-动手实践完整-demo-逐行讲解)
- [7. 实测验证：本地 + Linux 服务器双环境](#7-实测验证本地--linux-服务器双环境)
- [8. 经验总结：生产环境的坑与最佳实践](#8-经验总结生产环境的坑与最佳实践)
- [9. FAQ：高频疑问澄清](#9-faq高频疑问澄清)
- [10. 参考来源与验证边界](#10-参考来源与验证边界)

---

## 0. 阅读地图与验证环境

Java Agent 是很多框架的"隐形骨架"：APM 探针（SkyWalking、Pinpoint、Arthas）、Mock 工具（Mockito Inline）、代码覆盖率（JaCoCo）、热部署（JRebel）、在线诊断（ Arthas 的 `redefine`）都建立在它之上。但它也常被当作"黑盒配置"——知道加 `-javaagent` 参数，却说不清字节码是怎么被改的、为什么 `retransformClasses` 有时不生效、JDK 21 那条警告到底意味着什么。

本文按四层递进：**规范 → 原理 → 代码 → 经验**。

| 项目 | 本地环境 | 服务器环境 |
|---|---|---|
| 操作系统 | Windows（Git Bash） | Kylin Linux Advanced Server V10 (Lance) |
| 内核 | - | 4.19.90-52.70.v2207.ky10.x86_64 |
| JDK | 21.0.2（HotSpot，Oracle） | 21.0.2（OpenJDK，/opt/jdk/jdk-21.0.2） |
| 构建 | JDK 自带 javac/jar，无 Maven | 同左 |
| 验证日期 | 2026-12-01 | 2026-12-01 |

配套代码仓库：`https://pa.master336.cn:3080/share/java-demo-javaagent.git`，所有运行输出保存在 `output/` 目录，读者可逐条复现。

---

## 1. 一句话本质：Java Agent 到底是什么

> **Java Agent 是一段在 JVM 中运行的程序，它通过 `Instrumentation` API 在类加载前或运行时修改已加载类的字节码，从而在不改动业务源码的前提下改变程序行为。**

官方规范（`java.lang.instrument` 包）对 instrumentation 机制的定义非常克制：

> "Provides services that allow Java programming language agents to instrument programs running on the JVM. The mechanism for instrumentation is **modification of the bytecodes of methods**."

三个关键词需要拆开：

1. **"在 JVM 中运行"**：agent 不是外部进程，它和目标应用跑在同一个 JVM、同一进程里。这决定了它能看到应用的全部运行时状态，也决定了它一旦崩溃可能拖垮应用。
2. **"修改字节码"**：不是改源码、不是改 `.class` 文件落盘，而是在 JVM 定义类之前或之后，拦截 class 字节数组，返回修改后的版本。
3. **"不改动业务源码"**：这是它的全部价值——无侵入地织入日志、埋点、链路追踪、熔断逻辑。

### 1.1 两种启动形态

Java Agent 有两种启动形态，规范层面对应两个入口方法：

| 形态 | 入口方法 | 触发方式 | 时机 | 典型用途 |
|---|---|---|---|---|
| **静态启动** | `premain(String, Instrumentation)` | `-javaagent:xxx.jar` | 应用 `main` 方法**之前** | APM 探针、覆盖率、全局织入 |
| **动态加载** | `agentmain(String, Instrumentation)` | Attach API / 可执行 JAR | JVM **运行中** | 在线诊断、临时排障、热修复 |

它们不是"两种方式选其一"，而是同一套 `Instrumentation` 能力的两种接入时机。规范明确规定：命令行启动时**不会**调用 `agentmain`；运行时启动时**不会**调用 `premain`。一个 jar 可以同时声明两个入口类，JVM 按启动方式选用对应属性。

![Java Agent 全景](images/22-javaagent-overview.png)

*图 22：两条启动路径最终汇聚到同一套 Instrumentation 能力面*

---

## 2. 规范层：java.lang.instrument 与 JAR Manifest

### 2.1 premain 方法签名规范

规范规定 JVM 先尝试调用带 `Instrumentation` 参数的签名，若不存在再退回简单签名：

```java
// JVM 首先尝试
public static void premain(String agentArgs, Instrumentation inst)

// 若上面的方法不存在，尝试
public static void premain(String agentArgs)
```

几个容易踩坑的细节：

- 方法必须是 **`public static void`**，实例方法或非 public 都不会被识别。
- `agentArgs` 是 `-javaagent:jar=options` 中等号后的**整个字符串**，规范不做任何解析，由 agent 自行切分。例如 `-javaagent:agent.jar=k1=v1,k2=v2` 传进来的就是 `"k1=v1,k2=v2"`。
- 如果 agent 无法启动（类找不到、签名不符、`premain` 抛出未捕获异常），**JVM 会在应用 main 执行前中止**。这是静态 agent 的高危点——一个 bug 让整个应用起不来。

### 2.2 agentmain 方法签名规范

```java
public static void agentmain(String agentArgs, Instrumentation inst)
public static void agentmain(String agentArgs)   // 回退签名
```

与 `premain` 的关键差异在失败语义：

> 规范原文：If the agent cannot be started ... **the JVM will not abort**. If the `agentmain` method throws an uncaught exception it will be **ignored**.

动态 agent 启动失败**不会**终止 JVM，异常会被忽略（可能记录日志）。这让在线诊断更安全，但也意味着——**你的 agent 悄悄失败了可能没人知道**，必须自己打日志验证。

### 2.3 Manifest 属性：能力开关的全集

Agent 的能力不是"默认全开"，而是要在 JAR 包的 `META-INF/MANIFEST.MF` 里逐项声明。这是最常出错的地方，先给出完整的属性表：

| 属性 | 含义 | 缺失后果 |
|---|---|---|
| `Premain-Class` | `-javaagent` 启动时的入口类 | 命令行启动直接中止 |
| `Agent-Class` | 动态加载时的入口类 | 动态加载不启动 |
| `Can-Redefine-Classes` | 是否允许 `redefineClasses` | 默认 false，调用抛 `UnsupportedOperationException` |
| `Can-Retransform-Classes` | 是否允许 `retransformClasses` | 默认 false，调用抛异常 |
| `Can-Set-Native-Method-Prefix` | 是否允许包装 native 方法 | 默认 false，`setNativeMethodPrefix` 抛异常 |
| `Boot-Class-Path` | bootstrap class loader 的附加搜索路径 | 无（可选） |
| `Launcher-Agent-Class` | 可执行 JAR 内的 agent 入口 | 无（可选） |

**四个硬规则**（来自规范与实测）：

1. 布尔值**只有 `true`（大小写不敏感）视为真**，其他任何值都当 false。
2. Manifest 每行**不超过 72 字节**，超长要续行（下一行以单个空格开头）；**文件末尾必须有一个空行**。手写 MANIFEST.MF 时漏掉空行是经典故障。
3. `Premain-Class` 与 `Agent-Class` 可共存：命令行启动只看前者、忽略后者；动态加载只看后者、忽略前者。
4. Agent 类由 **system class loader** 加载，通常是定义应用 `main` 类的同一个加载器——但如果你用了自定义 system class loader，必须实现 `appendToClassPathForInstrumentation` 方法，否则 agent jar 加不进搜索路径。

![Manifest 与能力开关](images/24-manifest-caps.png)

*图 24：Manifest 属性决定运行时能力，忘记声明是"agent 不生效"的头号原因*

### 2.4 JDK 21 的重要变化：动态加载默认告警

在 JDK 21 上动态加载 agent，会看到这样的警告（本文实测原文）：

```
WARNING: A Java agent has been loaded dynamically (/root/javaagent-demo/build/jars/dynamic-agent.jar)
WARNING: If a serviceability tool is in use, please run with -XX:+EnableDynamicAgentLoading to hide this warning
WARNING: If a serviceability tool is not in use, please run with -Djdk.instrument.traceUsage for more information
WARNING: Dynamic loading of agents will be disallowed by default in a future release
```

规范原文对此有明确说明：

> "The JVM prints a warning on the standard error stream for each agent that it attempts to start in a running JVM. For the HotSpot VM, the JVM option `-XX:+EnableDynamicAgentLoading` is used to opt-in to allow dynamic loading of agents into a running JVM. This option **suppresses the warning**."

含义要读准确：

- 当前（JDK 21）动态加载**仍然可用**，警告是**预告性**的："未来版本将默认禁止"。
- `-XX:+EnableDynamicAgentLoading` 的作用是**抑制警告**，不是"开启功能"——功能本来就是开的。
- 如果警告不是你主动触发的（可能是某个依赖偷偷 attach），用 `-Djdk.instrument.traceUsage` 追踪来源。

这是架构选型信号：**依赖动态 attach 的工具链，要提前规划迁移到静态 `-javaagent` 注入**。

---

## 3. 原理层：JVMTI、JPLIS 与两条加载路径

### 3.1 三层架构：从 JVMTI 到你的 Agent

很多资料把 Java Agent 讲成"JVM 提供的魔法"，但实际上它有清晰的分层：

```
┌─────────────────────────────────────────────┐
│  你的 Java Agent (premain / agentmain)       │  ← 你写的代码
├─────────────────────────────────────────────┤
│  java.lang.instrument / Instrumentation     │  ← Java API 规范
├─────────────────────────────────────────────┤
│  JPLIS (JVMTI-based Java Instrumentation)   │  ← HotSpot 实现层
├─────────────────────────────────────────────┤
│  JVMTI (JVM Tool Interface, native C/C++)   │  ← 底层 native 接口
└─────────────────────────────────────────────┘
```

**JVMTI**（JVM Tool Interface）是面向工具开发者的 native 编程接口，规范定义：

> "The JVM Tool Interface (JVM TI) is a programming interface used by development and monitoring tools. It provides both a way to inspect the state and to control the execution of applications running in the JVM."

它是**双向**接口：agent 通过 **events** 接收 VM 事件通知（如类加载、VM 初始化），通过 **functions** 查询和控制 VM。关键机制是 **ClassFileLoadHook** 事件——类加载时把原始字节交给 agent 修改，这正是 Java Agent 能改字节码的底层来源。

JVMTI 的三种 instrumentation 方式：

| 方式 | 时机 | 说明 |
|---|---|---|
| Static | 加载前离线修改 class 文件 | agent 通常不知道类文件来源， impractical |
| Load-time | 类加载时通过 `ClassFileLoadHook` 拦截 | **最高效、最完整的一次性插桩** |
| Dynamic | `RetransformClasses` / `RedefineClasses` | 修改已加载甚至运行中的类，可选能力 |

**JPLIS** 是 HotSpot 中用 JVMTI 实现 `java.lang.instrument` 的那一层（Java Platform Instrumentation）。你在 Java 层调用 `inst.addTransformer(...)`，最终会转成 JVMTI 的 ClassFileLoadHook 注册。本文不展开 JPLIS 源码，但你可以用一个原生 agent 直观感受到"下面还有一层"——见 3.4 节。

### 3.2 静态启动路径：`-javaagent` 的完整时序

1. JVM 解析命令行，遇到 `-javaagent:<jarpath>[=<options>]`。
2. 读取 agent JAR 的 Manifest，找到 `Premain-Class`。
3. 用 system class loader 加载该类。
4. 反射查找 `premain(String, Instrumentation)` 或回退签名。
5. JVM 创建 `Instrumentation` 实例，调用 `premain(agentArgs, inst)`。
6. agent 在 `premain` 中注册 `ClassFileTransformer`。
7. `premain` 返回，JVM 继续执行应用 `main`。
8. 此后每次类加载，注册的 transformer 都会被回调。

**关键时序证据**（本文实测）：`premain` 里 `getAllLoadedClasses().length` 是 **955**（服务器）/ **977**（本地），说明此时 JVM 自身和基础类库已加载大量类，但**业务类还没加载**——这正是 load-time transform 能拦截业务类的窗口期。

多个 agent 时的顺序：规范规定 `premain` 按命令行中 agent 的**出现顺序**调用，同一 jar 路径可被多个 agent 使用。

### 3.3 动态加载路径：Attach API 内幕

`Attach API`（`com.sun.tools.attach`）是动态加载的客户端机制。核心调用：

```java
VirtualMachine vm = VirtualMachine.attach(pid);   // 附加到目标 JVM
vm.loadAgent(agentJarPath, options);               // 让目标 VM 加载 agent
vm.detach();                                       // 断开连接
```

流程拆解：

1. `VirtualMachine.list()` 通过各 `AttachProvider` 枚举本机 JVM，通常 PID 就是标识符。
2. `attach(pid)` 让目标 JVM 启动一个 **Attach Listener** 线程，建立本地通信通道（Linux 上是 `/tmp/.attach_pid<pid>` + Unix domain socket）。
3. `loadAgent(jar, opts)` 把 jar 路径传给目标 VM；目标 VM 按 `java.lang.instrument` 规范把 jar 加入 system classpath，读取 `Agent-Class`，调用 `agentmain`。**`loadAgent` 会阻塞直到 `agentmain` 返回**。
4. `detach()` 断开连接，之后对该 `VirtualMachine` 对象的任何操作都会抛 `IOException`。

**实测捕获的关键细节**（`output/linux-dynamic-attach.txt`）：

```
[DynamicAgent] thread=Attach Listener | contextClassLoader=null
```

`agentmain` 运行在目标 VM 的 **Attach Listener** 线程上，且 `contextClassLoader=null`——这解释了一个常见坑：在 `agentmain` 里用 `Thread.currentThread().getContextClassLoader()` 加载资源会失败，应显式使用 agent 类自己的加载器或 `Class.forName(name, true, SomeAgent.class.getClassLoader())`。

**self-attach 限制**：规范层面 Attach API 文档未描述 self-attach 限制，但 HotSpot 实现禁止 JVM attach 自己（防止死锁），所以诊断工具必须是**独立进程** attach 目标进程——这也是本文用 `AttachLoader` 单独启动一个 java 进程的原因。

### 3.4 底层实证：一个 JVMTI native Agent

为了证明"Java Agent 下面还有一层"，我们在服务器编译并运行了一个 C 编写的 JVMTI agent（见 `native/jvmti_agent.c`）：

```bash
gcc -shared -fPIC -I$JAVA_HOME/include -I$JAVA_HOME/include/linux \
    -o build/libjvmti_agent.so native/jvmti_agent.c
java -agentpath:/root/javaagent-demo/build/libjvmti_agent.so=trace -cp build/jars/app.jar demo.BusinessApp 2
```

真实输出：

```
[JVMTI] Agent_OnLoad called | options=trace
[JVMTI] AddCapabilities(can_generate_vm_object_alloc_events) = 0
[JVMTI] callbacks registered, returning JNI_OK
[JVMTI] VMInit event: JVM reached live phase
BUSINESS_PID=34567
APP_CALL_1=Hello from v1
APP_CALL_2=Hello from v1
APP_END=2026-12-01T16:55:07.080843331
[JVMTI] VMDeath event: JVM shutting down
[JVMTI] Agent_OnUnload called
```

生命周期一目了然：`Agent_OnLoad`（VM 初始化早期）→ `VMInit`（进入 live phase）→ 应用运行 → `VMDeath` → `Agent_OnUnload`。JVMTI 规范特别强调 `Agent_OnLoad` 的时机：

> "It will be called early enough in VM initialization that: system properties may be set before they have been used in the start-up of the VM; the full set of capabilities is still available; no bytecodes have executed; no classes have been loaded."

这解释了为什么很多 JVM 配置类能力（如某些 transformer 相关的 capabilities）只能在 `OnLoad` 阶段申请，而 live phase（对应 `Agent_OnAttach`）中"some capabilities may not be available"。

---

## 4. 核心能力：Instrumentation API 逐项拆解

`Instrumentation` 是 agent 拿到的"控制台"。下面按使用频率与重要性逐项拆解，每项都结合本文 demo 的实际输出。

### 4.1 addTransformer：注册字节码转换器

```java
void addTransformer(ClassFileTransformer transformer, boolean canRetransform)
```

这是**最核心**的 API。注册的 transformer 会看到：

- 所有后续的类加载（除 transformer 自身依赖的类）
- `redefineClasses` 触发的重新定义
- 若 `canRetransform=true`，还包括 `retransformClasses` 触发的重转换

**顺序规则**：多个 transformer 按注册顺序调用，前一个的输出是后一个的输入（链式）。transformer 抛异常时，**JVM 仍会调用后续 transformer**（规范原文保证），但抛异常的那个的转换结果被忽略。

**canRetransform 的意义**：这是 `retransformClasses` 生效的前提。若某 transformer 注册时传 `false`，重转换时它**不会重新执行**，而是复用上次转换的字节——这一点在排查"动态 attach 后增强没生效"时至关重要。

**同一 transformer 不要重复注册**：规范明确 "strongly discouraged"，重复注册会导致同一类被增强多次。

### 4.2 ClassFileTransformer.transform 的五个参数

```java
byte[] transform(ClassLoader loader,
                 String className,
                 Class<?> classBeingRedefined,
                 ProtectionDomain protectionDomain,
                 byte[] classfileBuffer)
```

| 参数 | 含义 | 实测值（premain 场景） |
|---|---|---|
| `loader` | 定义该类的加载器；bootstrap 加载的类为 null | `AppClassLoader@4e0e2f2a` |
| `className` | 类的**内部名**，斜杠分隔 | `demo/Greeting` |
| `classBeingRedefined` | 首次加载为 null；重定义/重转换时非 null | `false`（首次）/ `true`（动态重转换） |
| `protectionDomain` | 保护域，用于安全判断 | - |
| `classfileBuffer` | 原始 class 字节（校验前） | 288 bytes |

返回值 `null` 表示"不修改"，这是绝大多数类的正确返回——**过滤必须尽早**，否则每个类加载都做全量扫描会拖慢启动。

![ClassFileTransformer 回调时序](images/23-transform-timing.png)

*图 23：load-time transform 与 redefine/retransform 的时序对比*

### 4.3 redefineClasses vs retransformClasses：最容易混淆的一对

这是面试和生产排障的高频考点。规范定义清晰但反直觉：

**redefineClasses（重定义）**：

> "This method is used to replace the definition of a class **without reference to the existing class file bytes**, as one might do when recompiling from source for fix-and-continue debugging."

即：拿一份**全新的 class 字节**整体替换类定义，完全绕开"初始字节"和 transformer。适合"我重新编译了一个新版本类，热替换进去"的 fix-and-continue 场景。

**retransformClasses（重转换）**：

> "This function facilitates the instrumentation of already loaded classes... This function **reruns the transformation process** (whether or not a transformation has previously occurred)."

即：从**初始 class 字节**出发，重新跑一遍所有 transformer 链，把结果作为新定义。注意规范列出的精确步骤：

1. starting from the initial class file bytes
2. 对每个 `canRetransform=false` 的 transformer：复用上次 transform 返回的字节（**不再调用** transform 方法）
3. 对每个 `canRetransform=true` 的 transformer：重新调用 transform 方法
4. 安装转换后的字节作为新定义

**关键：初始字节不等于原始 class 文件的精确副本**。规范特意提醒：

> "The initial class file bytes represent the bytes passed to `ClassLoader.defineClass` or `redefineClasses` (before any transformations were applied), **however they might not exactly match them**. The constant pool might not have the same layout... Some attributes may not be present."

含义：别指望从初始字节里找到和 `.class` 文件逐字节相同的内容——constant pool 顺序可能变了、某些属性可能被剥离。本文的 `ClassFilePatcher` 用"遍历常量池按 tag 解析"而非"固定偏移硬编码"，正是为了健壮性。

**两者共同的语义边界**（规范原文，必须记住）：

- 若被重定义/重转换的方法**有活动栈帧，旧栈帧继续执行旧字节码**，新调用才使用新版本。
- **不触发类初始化**：`redefining a class does not cause its initializers to be run`。
- **静态变量保持原值**。
- **已存在的实例不受影响**（实例字段布局不变）。

### 4.4 结构变更限制：为什么不能随便加字段

`redefineClasses` 和 `retransformClasses` 都受 JVMTI RedefineClasses 约束，**不允许随意的结构 change**——典型限制包括：不能增删字段、不能增删方法、不能改方法签名、不能改继承关系。规范把具体约束委托给 JVMTI，并在 API 层保证：

> "If this method throws an exception, **no classes have been redefined**."（原子性）

即批量重定义时，只要有一个类失败，整个操作回滚。

实践结论：**需要改结构（加字段、加方法）时，走 load-time transform**——在类首次定义前把字段/方法插进去；对已加载类只能改方法体这类"非结构"内容。

### 4.5 getAllLoadedClasses / getObjectSize / 其他能力

- **`getAllLoadedClasses()`**：返回 JVM 当前所有已加载类，**包含数组类、隐藏类、接口**。本文实测 premain 阶段 955 个，动态 agentmain 阶段 1360 个。用途：查找目标类、统计类数量。注意：遍历时不要做重操作，此方法本身有开销。
- **`getObjectSize(Object)`**：返回**浅层大小**的实现相关近似值。规范原文：

  > "Returns an implementation-specific approximation of the amount of storage consumed by the specified object. The result may include some or all of the object's overhead, and thus is useful for **comparison within an implementation but not between implementations**."

  实测 `SizeTarget`（int + long + String ref + int[16] ref）为 **32 bytes**——只算对象头+字段引用，不含 `int[16]` 数组本身。想要对象图总大小，需要自己递归遍历或用 GraphLayout 类方案。
- **`isRedefineClassesSupported()` / `isRetransformClassesSupported()` / `isNativeMethodPrefixSupported()`**：运行时能力探测。规范要求同一 JVM 实例内多次调用返回**恒定值**。生产 agent 应在 `premain` 里探测一次并缓存，不支持就降级或明确报错。
- **`appendToBootstrapClassLoaderSearch(JarFile)`**：把包含支持类的 jar 追加到 bootstrap 搜索路径。**严重警告**（规范原文）：jar 里只能放要给 bootstrap 加载的插桩支持类，否则会引发难以诊断的 `IllegalAccessError`。因为 JVM 保证"解析失败的符号引用后续重试仍失败"，一旦错误加载，无法挽回。
- **`setNativeMethodPrefix(transformer, prefix)`**：native 方法没有字节码，无法直接插桩。此 API 允许把 `native foo()` 包装成"非 native 的 `foo()` + native 的 `wrapped_foo()`"，从而织入逻辑。规范要求 Manifest 开启 `Can-Set-Native-Method-Prefix: true`。

---

## 5. 字节码增强的本质：一次常量池改写

### 5.1 demo 的设计：不用 ASM 也能改字节码

大多数文章讲字节码增强直接用 ASM/ByteBuddy，读者看不到"改"的过程。本文反其道而行：**手写一个最小的 class 文件解析器，只做"等长 UTF8 常量替换"**，把本质暴露出来。

目标类 `demo.Greeting`：

```java
public final class Greeting {
    public static String message() {
        return "Hello from v1";   // 这个字符串存在常量池的 CONSTANT_Utf8 里
    }
}
```

字符串字面量 `"Hello from v1"` 在编译后不是直接编码在 `return` 指令里，而是作为 `CONSTANT_Utf8` 项存在常量池，`ldc` 指令通过索引引用它。只要把常量池里这个 UTF8 项的内容从 v1 改成 v2，且**长度不变**（`Hello from v1` 与 `Hello from v2` 都是 13 字节），就可以**原地覆盖字节**，无需重排常量池、无需修正任何偏移或长度字段。

### 5.2 解析器实现要点

`agent/ClassFilePatcher.java` 的核心逻辑：

```java
int cpCount = readU2(classBytes, 8);   // 常量池项数，位于偏移 8
int pos = 10;                           // 常量池从偏移 10 开始
for (int i = 1; i < cpCount; i++) {
    int tag = out[pos] & 0xFF;
    switch (tag) {
        case 1: { // CONSTANT_Utf8: u2 length + bytes
            int len = readU2(out, pos + 1);
            int dataStart = pos + 3;
            if (len == fromBytes.length
                    && Arrays.equals(Arrays.copyOfRange(out, dataStart, dataStart + len), fromBytes)) {
                System.arraycopy(toBytes, 0, out, dataStart, toBytes.length);
                hits++;
            }
            pos = dataStart + len;
            break;
        }
        case 3: case 4:  pos += 5; break;                    // Integer, Float
        case 5: case 6:  pos += 9; i++; break;               // Long, Double 占两个槽
        case 7: case 8: case 16: case 19: case 20:           // Class, String, MethodType...
            pos += 3; break;
        case 9: case 10: case 11: case 12: case 17: case 18:
            pos += 5; break;
        case 15: pos += 4; break;                            // MethodHandle
        default: return null;                                // 未知 tag，放弃修改
    }
}
return hits > 0 ? out : null;   // null = 告诉 JVM「不修改」
```

关键点：

1. **常量池下标从 1 开始**，不是 0。
2. **Long/Double 占两个槽位**（`i++`），否则后续解析全错——这是手写解析器的经典 bug。
3. 不同 tag 的长度不同，必须按 JVM 规范逐项跳过。
4. 遇到未知 tag 直接放弃修改（返回 null），保证绝不破坏 class 文件——**agent 的鲁棒性优先于增强能力**。

实测输出证明真的改了：

```
[Transformer] className=demo/Greeting | loader=AppClassLoader@4e0e2f2a | redefining=false | inBuffer=288 bytes
[Transformer] patched=true | outBuffer=288 bytes
APP_CALL_1=Hello from v2
```

输入输出都是 288 字节（等长替换），业务调用输出从 v1 变 v2。

### 5.3 与真实字节码框架的对照

| 方案 | 抽象层级 | 适用场景 | 本文为何不用 |
|---|---|---|---|
| 手写常量池替换 | 字节级 | 等长字符串替换、教学 | 正是本文要演示的本质 |
| ASM | 指令级（ visitor + 操作码） | 精细插桩、性能敏感 | 需第三方依赖，掩盖底层机制 |
| ByteBuddy | 源码级 fluent API | 快速开发、复杂增强 | 同上 |
| Javassist | 源码字符串级 | 简单易用 | 同上 |

生产环境应当用 ASM/ByteBuddy——它们处理了栈帧计算、常量池扩容、verifier 兼容等大量细节。本文手写版本是**教学显微镜**，不是生产工具。

---

## 6. 动手实践：完整 demo 逐行讲解

代码结构（仓库 `java-demo-javaagent.git`）：

```
agent-repo/
├── build.sh                       # 构建脚本（Windows Git Bash / Linux 通用）
├── manifests/
│   ├── premain.mf                 # 静态 agent Manifest
│   └── agentmain.mf               # 动态 agent Manifest
├── src/
│   ├── demo/
│   │   ├── Greeting.java          # 被增强的目标类（v1 字符串）
│   │   ├── BusinessApp.java       # 常驻应用，打印 PID，周期调用
│   │   └── SizeTarget.java        # getObjectSize 测试对象
│   └── agent/
│       ├── ClassFilePatcher.java  # 零依赖常量池替换器
│       ├── PremainAgent.java      # 静态 agent 入口
│       ├── DynamicAgent.java      # 动态 agent 入口
│       └── AttachLoader.java      # attach 客户端工具
├── native/jvmti_agent.c           # JVMTI native agent
└── output/                        # 真实运行输出（7 份）
```

### 6.1 PremainAgent：静态 agent 的完整骨架

```java
public static void premain(String agentArgs, Instrumentation inst) {
    System.out.println("[PremainAgent] agentArgs=" + agentArgs);
    printCapabilities(inst);

    inst.addTransformer(new ClassFileTransformer() {
        @Override
        public byte[] transform(ClassLoader loader, String className,
                                Class<?> classBeingRedefined,
                                ProtectionDomain pd, byte[] classfileBuffer) {
            if (!"demo/Greeting".equals(className)) return null;   // 尽早过滤
            byte[] patched = ClassFilePatcher.replaceUtf8(
                    classfileBuffer, "Hello from v1", "Hello from v2");
            return patched;
        }
    }, false);

    demo.SizeTarget probe = new demo.SizeTarget(1, "probe", 16);
    System.out.println("[PremainAgent] SizeTarget shallow size ~= "
                      + inst.getObjectSize(probe) + " bytes");
}
```

四个教学点：

1. **尽早过滤**：第一行就判断 className，非目标类立即返回 null。
2. **能力探测**：`printCapabilities` 打印四个能力开关，确认 Manifest 生效。
3. **getObjectSize 调用时机**：在 premain 里直接 `new demo.SizeTarget(...)`——此时业务类尚未加载，但这会**触发目标类加载**，是个有争议的做法。生产 agent 应避免在 premain 里主动加载业务类，本文仅为演示。
4. **canRetransform=false**：静态场景用不到重转换，明确传 false。

### 6.2 DynamicAgent：agentmain 与 retransformClasses

```java
public static void agentmain(String agentArgs, Instrumentation inst) {
    System.out.println("[DynamicAgent] BEFORE retransform: " + demo.Greeting.message());

    inst.addTransformer(transformer, true);   // 关键：canRetransform = true

    Class<?> target = findLoadedClass(inst, "demo.Greeting");
    inst.retransformClasses(target);

    System.out.println("[DynamicAgent] AFTER retransform: " + demo.Greeting.message());
}
```

这里有个**微妙但重要**的现象：实测中 `BEFORE` 输出 `Hello from v1`、`AFTER` 输出 `Hello from v2`，说明 `retransformClasses` 返回后**立刻生效**——因为 `Greeting.message()` 是静态方法，调用发生在 `agentmain` 内，属于"新调用"，符合规范"活动栈帧继续旧的、新调用用新的"的语义。

注意：`canRetransform=true` 是硬性前提。若 Manifest 未开启 `Can-Retransform-Classes`，`addTransformer(t, true)` 本身就会抛 `UnsupportedOperationException`。

### 6.3 AttachLoader：独立进程 attach 目标

```java
VirtualMachine vm = VirtualMachine.attach(pid);
try {
    System.out.println("[AttachLoader] attached. java.version="
        + vm.getSystemProperties().getProperty("java.version"));
    vm.loadAgent(agentJar, opts);      // 阻塞直到 agentmain 返回
} finally {
    vm.detach();
}
```

用于在另一个进程里附加到目标 JVM。注意 `loadAgent` 的 jar 路径是**目标 VM 文件系统上的路径**——跨机器 attach 时必须传目标机器可见的路径（本文本地与服务器都是同机 attach，用绝对路径）。

### 6.4 构建脚本：跨平台零依赖

`build.sh` 只依赖 JDK 的 `javac`/`jar`，允许通过 `JAVA_HOME` 覆盖：

```bash
JAVA_HOME=/opt/jdk/jdk-21.0.2 ./build.sh
```

它做四件事：编译所有源码 → 打 `app.jar`（只含 demo 包）→ 打 `premain-agent.jar` → 打 `dynamic-agent.jar`（含 Premain-Class 与 Agent-Class 双入口）。刻意把 agent 类与应用类分开打包，避免"agent jar 里混进业务类"导致类加载混乱。

---

## 7. 实测验证：本地 + Linux 服务器双环境

所有命令与输出均来自真实执行，`output/` 目录下保存原始日志。

### 7.1 构建

```bash
# 本地 Windows（Git Bash）与 Linux 通用
./build.sh
```

```
[build] JDK javac: javac 21.0.2
[build] done.
[build] jars:
-rw-r--r-- 1 Administrator 197108 2436 ... app.jar
-rw-r--r-- 1 Administrator 197108 8667 ... dynamic-agent.jar
-rw-r--r-- 1 Administrator 197108 8656 ... premain-agent.jar
```

### 7.2 场景一：基线（无 agent）

```bash
java -cp build/jars/app.jar demo.BusinessApp 2
```

```
BUSINESS_PID=34069
APP_START=2026-12-01T16:54:55.402335332
APP_CALL_1=Hello from v1
APP_CALL_2=Hello from v1
APP_END=2026-12-01T16:54:57.403897687
```

### 7.3 场景二：静态 premain 增强

```bash
java -javaagent:build/jars/premain-agent.jar=trace-arg -cp build/jars/app.jar demo.BusinessApp 3
```

服务器真实输出（`output/linux-premain.txt`）：

```
[PremainAgent] agentArgs=trace-arg
[Capabilities] isRedefineClassesSupported=true | isRetransformClassesSupported=true | isNativeMethodPrefixSupported=true | isModifiableClass(String)=true
[PremainAgent] SizeTarget shallow size ~= 32 bytes
[PremainAgent] allLoadedClasses=955 (before main)
[PremainAgent] transformer registered.
BUSINESS_PID=34033
APP_START=2026-12-01T16:54:52.226280667
[Transformer] className=demo/Greeting | loader=jdk.internal.loader.ClassLoaders$AppClassLoader@4e0e2f2a | redefining=false | inBuffer=288 bytes
[Transformer] patched=true | outBuffer=288 bytes
APP_CALL_1=Hello from v2
APP_CALL_2=Hello from v2
APP_CALL_3=Hello from v2
APP_END=2026-12-01T16:54:55.236617845
```

**结论**：`agentArgs` 正确传递；三个能力开关全 true（Manifest 生效）；transformer 命中目标类并改写字节；业务输出 v1→v2。

### 7.4 场景三：动态 attach + retransform（核心验证）

步骤 1：后台启动应用（服务器用 `setsid` + 绝对路径 java + `</dev/null` 避免 SSH channel 超时）：

```bash
setsid /opt/jdk/jdk-21.0.2/bin/java -cp build/jars/app.jar demo.BusinessApp 120 \
  > build/dynamic-app.log 2>&1 < /dev/null & disown
```

步骤 2：独立进程 attach：

```bash
java --add-modules jdk.attach -cp build/classes agent.AttachLoader load <pid> \
  /root/javaagent-demo/build/jars/dynamic-agent.jar linux-dyn-arg
```

服务器真实输出（`output/linux-dynamic-attach.txt`）：

```
[AttachLoader] attach to pid=34888 jar=/root/javaagent-demo/build/jars/dynamic-agent.jar
[AttachLoader] attached. system props: java.version=21.0.2
[AttachLoader] loadAgent returned.
[AttachLoader] detached.

(app 日志)
APP_CALL_1=Hello from v1
APP_CALL_2=Hello from v1
APP_CALL_3=Hello from v1
WARNING: A Java agent has been loaded dynamically (/root/javaagent-demo/build/jars/dynamic-agent.jar)
WARNING: If a serviceability tool is in use, please run with -XX:+EnableDynamicAgentLoading to hide this warning
WARNING: If a serviceability tool is not in use, please run with -Djdk.instrument.traceUsage for more information
WARNING: Dynamic loading of agents will be disallowed by default in a future release
[DynamicAgent] agentmain entered, agentArgs=linux-dyn-arg
[DynamicAgent] thread=Attach Listener | contextClassLoader=null
[DynamicAgent] BEFORE retransform: Hello from v1
[DynamicTransformer] called | classBeingRedefined=true | in=288
[DynamicTransformer] patched=true
[DynamicAgent] retransformClasses OK for demo.Greeting
[DynamicAgent] AFTER retransform: Hello from v2
[DynamicAgent] SizeTarget shallow size ~= 32 bytes
[DynamicAgent] allLoadedClasses now=1360
[DynamicAgent] agentmain done.
APP_CALL_4=Hello from v2
APP_CALL_5=Hello from v2
APP_CALL_6=Hello from v2
APP_CALL_7=Hello from v2
```

**五条硬证据**：

1. **进程未重启**：PID 34888 全程不变，`APP_CALL` 连续递增。
2. **行为确实改变**：attach 前 v1，attach 后 v2。
3. **重转换参数正确**：`classBeingRedefined=true` 证明走的是 retransform 路径，不是首次加载。
4. **attach 线程特征**：`Attach Listener` 线程、`contextClassLoader=null`。
5. **JDK 21 警告原文**：四条 WARNING 完整捕获，印证 2.4 节的规范分析。

本地 Windows 也完成了同样验证（`output/dynamic-app.txt`），行为一致，区别仅在 PID 与路径。

### 7.5 场景四：JVMTI native agent

见 3.4 节，服务器编译（gcc 7.3.0）与运行均成功，完整生命周期事件被捕获。

### 7.6 一个失败案例：SSH 后台进程的坑

首次尝试时，应用用 `setsid ... & echo STARTED` 启动后，attach 报：

```
java.io.IOException: 没有那个进程
    at jdk.attach/sun.tools.attach.VirtualMachineImpl.sendQuitTo(Native Method)
```

原因不是 attach API 的问题，而是应用循环次数（20 秒）在脚本多次往返中已跑完，进程自然退出。改为 120 秒循环并在 attach 前用 `kill -0 <pid>` 确认存活后成功。

**经验**：验证 attach 类功能时，务必先确认目标进程仍存活；`kill -0` 是零成本检查。这也是历史经验中反复出现的坑——SSH 自动化下进程生命周期与脚本时序容易错配。

---

## 8. 经验总结：生产环境的坑与最佳实践

![生产实践](images/25-production-practice.png)

*图 25：风险、约束与排错路径*

### 8.1 动态加载的默认告警与合规

- **JDK 21 现状**：动态加载可用但有警告；未来版本将默认禁止。生产工具链应规划静态化（在启动脚本里统一加 `-javaagent`）。
- 若确认动态加载来自可信服务化工具，用 `-XX:+EnableDynamicAgentLoading` 消除噪音；否则用 `-Djdk.instrument.traceUsage` 找出是谁加载的。
- Java Agent 是**同进程、高权限**代码。官方规范明确把"验证 agent 可信性"的责任交给部署者——第三方 agent jar 必须像审查依赖一样审查。

### 8.2 transformer 性能与死锁

- **尽早过滤**：`transform` 第一行判断 className，非目标立即 `return null`。一个全量扫描的 transformer 会让每个类（本例 955+）加载都变慢。
- **不要在 transform 里做重操作**：反射、I/O、锁、阻塞调用都应避免。transform 发生在类加载的敏感窗口，容易引发类加载死锁（经典的 "deadlock in class loading"）。
- **幂等设计**：同一类可能被多次 transform（load + redefine + retransform）。给增强加"是否已增强"标记，避免重复织入导致逻辑翻倍。
- **异常处理**：transformer 抛异常不会中断其他 transformer，但你的增强会静默失效——用 try-catch 包裹并记录日志。

### 8.3 类加载器与可见性

- agent 类由 **system class loader** 加载。若业务类由自定义加载器（如 Spring Boot 的 LaunchedURLClassLoader、容器的 WebappClassLoader）加载，agent 直接 `Class.forName("业务类")` 会失败。
- 正确做法：在 `transform` 回调里用参数 `loader` 或 `classBeingRedefined` 拿到目标类的加载器；或通过 `inst.getAllLoadedClasses()` 遍历匹配 `Class<?>` 对象。
- `agentmain` 运行在 Attach Listener 线程，`contextClassLoader=null`——不要用 TCCL 加载资源。
- 通过 `appendToBootstrapClassLoaderSearch` 注入的支持类，只能依赖 bootstrap 加载的类，否则 `IllegalAccessError`。用**独特包名**避免与应用类重名。

### 8.4 redefine/retransform 的结构限制

- 改方法体（如本例换字符串常量）→ 可用 redefine/retransform。
- 加字段、加方法、改签名、改继承 → 只能 load-time transform（首次定义前改字节）。
- 批量重定义具有原子性：一个失败全部回滚。
- 活动栈帧继续跑旧字节码——**别指望 retransform 能立即改变正在执行的方法**。
- 静态变量保持原值、已存在实例不受影响——热修复要设计状态迁移逻辑。

### 8.5 可观测性与验证闭环

- agent 启动时打印能力探测结果、版本、关键配置，让"是否生效"可验证。
- 记录 transform 命中次数、输入输出字节长度（本文输出中的 `inBuffer/outBuffer`），形成"确实改了字节码"的证据链。
- 灰度策略：先 `-javaagent` 静态注入小流量验证，再考虑动态 attach。APM 探针普遍采用静态注入，正是这个原因。
- 本文的验证闭环：基线(v1) → 静态增强(v2) → 动态重转换(v1→v2，进程不变)，三步对比让任何一步失效都能被定位。

### 8.6 排错速查表

| 现象 | 首要怀疑 | 检查方法 |
|---|---|---|
| agent 完全没生效 | Manifest 属性名拼写/值非 true、末尾缺空行 | `unzip -p agent.jar META-INF/MANIFEST.MF` |
| `UnsupportedOperationException` | 能力未声明 | `isRetransformClassesSupported()` + Manifest |
| transform 没被调用 | className 过滤写错（用了点号而非斜杠） | 打印所有 className 观察 |
| retransform 后行为没变 | transformer 注册时 `canRetransform=false`；或改的是活动栈帧 | 检查 `addTransformer(t, true)` |
| 动态加载报 Warning | JDK 21 预期行为 | `-XX:+EnableDynamicAgentLoading` 或改静态注入 |
| attach 报"没有那个进程" | 目标进程已退出/权限不足 | `kill -0 <pid>`、`jps -l` |
| 类加载死锁 | transform 里做了阻塞操作 | jstack 看线程栈 |
| `IllegalAccessError` | bootstrap 注入类与应用类重名 | 用独特包名，精简注入 jar |

---

## 9. FAQ：高频疑问澄清

**Q1：Java Agent 和 JVMTI Agent 是一回事吗？**
不是。JVMTI Agent 是 native（C/C++）层面，通过 `-agentlib`/`-agentpath` 加载，能力最强（可申请各种 capabilities、监听事件）。Java Agent 是 Java 层面，通过 `-javaagent` 加载，建立在 JPLIS（JVMTI 的 Java 封装）之上。本文 3.4 节的 native agent 演示了底层。

**Q2：`premain` 和 `agentmain` 能写在同一个类里吗？**
可以，且常见。一个 jar 的 Manifest 同时声明 `Premain-Class` 和 `Agent-Class` 指向同一个类，该类同时实现两个静态方法即可。本文 `dynamic-agent.jar` 就是双入口。

**Q3：为什么我的 `getObjectSize` 结果和对象实际内存不符？**
规范明确它是"实现相关的近似值"，且是**浅层**大小（不含引用对象）。要算对象图总大小需递归遍历引用。跨 JVM 实现不可比。

**Q4：agent 能修改 JDK 自带的类（如 `java.lang.String`）吗？**
load-time transform 理论上可以拦截 bootstrap 加载的类，但要极其小心：注入的支持类只能依赖 bootstrap 可见的类，且修改核心类风险极高。生产 APM 工具对 JDK 类插桩都有严格的白名单和兼容矩阵。

**Q5：动态 attach 在本地 Windows 上为什么有时失败？**
HotSpot 禁止 self-attach（JVM 附加自己），且 Windows 上权限/进程可见性更严格。用独立进程 attach（本文做法）通常可解决。Linux 还需注意 `/tmp/.attach_pid<pid>` 文件权限和 uid 一致性。

**Q6：retransform 会不会重新执行所有 transformer？**
不会"所有"。`canRetransform=false` 的 transformer 不重新执行（复用上次结果），只有 `canRetransform=true` 的才重新调用。这是规范明确的四步流程。

---

## 10. 参考来源与验证边界

### 10.1 权威来源

1. Oracle. *Java SE 21 API Specification — `java.lang.instrument` package summary*. https://docs.oracle.com/en/java/javase/21/docs/api/java.instrument/java/lang/instrument/package-summary.html — premain/agentmain 签名、Manifest 属性、启动失败语义、动态加载警告、类加载可见性。
2. Oracle. *Java SE 21 API Specification — `Instrumentation`*. https://docs.oracle.com/en/java/javase/21/docs/api/java.instrument/java/lang/instrument/Instrumentation.html — addTransformer、redefine/retransform 精确步骤与限制、getObjectSize、appendTo*、setNativeMethodPrefix。
3. Oracle. *Java SE 21 API Specification — `ClassFileTransformer`*. https://docs.oracle.com/en/java/javase/21/docs/api/java.instrument/java/lang/instrument/ClassFileTransformer.html — transform 回调契约。
4. Oracle. *Java SE 21 API Specification — `com.sun.tools.attach.VirtualMachine`*. https://docs.oracle.com/en/java/javase/21/docs/api/jdk.attach/com/sun/tools/attach/VirtualMachine.html — attach/loadAgent/detach 规范。
5. OpenJDK. *JVM(TM) Tool Interface 21.0.0 Specification*. https://docs.oracle.com/en/java/javase/21/docs/specs/jvmti.html — JVMTI 定义、Agent_OnLoad/OnAttach/OnUnload、capabilities、ClassFileLoadHook、三种 instrumentation 方式。
6. OpenJDK. *The Java Virtual Machine Specification, Java SE 21* — class 文件格式（常量池 tag、Utf8 结构），用于本文 `ClassFilePatcher` 实现。
7. OpenJDK JEP 451? / JDK 21 Release Notes — 动态加载 agent 警告相关（本文以官方 API 文档中的 WARNING 原文与 `-XX:+EnableDynamicAgentLoading` 说明为准，不引用未经核实的 JEP 编号）。

### 10.2 验证边界（诚实声明）

- 本文所有 Java 示例在 **JDK 21.0.2**（本地 Oracle HotSpot + 服务器 OpenJDK HotSpot）实测通过；其他 JDK 版本行为（尤其动态加载告警）可能不同。
- JVMTI native agent 在服务器用 **gcc 7.3.0** 编译运行成功；Windows 未编译 native 示例（无 gcc 环境），相关输出仅来自 Linux。
- `ClassFilePatcher` 只支持**等长 UTF8 常量替换**，是教学用最小实现，**不能作为生产字节码框架**；生产请用 ASM/ByteBuddy/Javassist。
- JDK 21 的动态加载警告为实测原文；"未来版本默认禁止"是警告中的官方措辞，本文未对未来 JDK 版本实际行为做验证。
- self-attach 限制、自定义 system class loader 的 `appendToClassPathForInstrumentation` 要求等内容，来自实现行为与规范说明，本文未逐一构造失败场景复现。
- 服务器 IP 仅作为实测环境证据；所有涉及凭据的临时脚本在验证后已删除，仓库不含任何密码。

---

## 结语

Java Agent 的知识链条可以浓缩成一句话：**规范定义入口与能力，JPLIS/JVMTI 提供底层机制，Instrumentation 暴露 API，ClassFileTransformer 执行字节码改写，生产经验决定它是否可靠。**

本文用手写常量池替换把"改字节码"这件事拆到肉眼可读的粒度，并用本地 + 服务器双环境的五组真实输出，验证了从静态 premain 到动态 retransform 的完整链路。希望读者不再把 `-javaagent` 当成魔法参数，而是能说清它背后每一层发生了什么。

> 配套代码与全部运行输出：`https://pa.master336.cn:3080/share/java-demo-javaagent.git`
