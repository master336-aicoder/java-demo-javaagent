# Java Agent 深度实践 · 配套代码仓库

配套博客：[JavaAgent原理深度实践.md](./JavaAgent原理深度实践.md)（含原理、规范、源码讲解、实测输出与经验总结，配图在 `images/`）。

本仓库的 demo 目标是**零第三方依赖**：只用 JDK 自带的 `javac`/`jar`/`java`，不用 Maven、不用 ASM/ByteBuddy。字节码增强部分手写了 class 常量池解析器，把"改字节码"这件事拆到肉眼可读的粒度，适合学习原理。

## 环境要求

- JDK 9+（**推荐 JDK 21**，本文实测版本为 21.0.2；动态加载告警行为与版本相关）
- Linux / macOS / Windows Git Bash 均可运行 `build.sh`（POSIX shell）
- 动态 attach 示例需要目标进程仍在运行，且 attach 客户端是**独立进程**（HotSpot 禁止 self-attach）
- 可选：gcc（仅用于编译 `native/jvmti_agent.c`）

## 目录结构

```
.
├── JavaAgent原理深度实践.md      # 深度博客正文
├── build.sh                      # 构建脚本（跨平台）
├── manifests/
│   ├── premain.mf                # 静态 agent Manifest
│   └── agentmain.mf              # 动态/双入口 agent Manifest
├── src/
│   ├── demo/
│   │   ├── Greeting.java         # 目标类，字符串常量 "Hello from v1"
│   │   ├── BusinessApp.java      # 常驻应用，打印 PID，周期调用
│   │   └── SizeTarget.java       # getObjectSize 测试对象
│   └── agent/
│       ├── ClassFilePatcher.java # 零依赖常量池等长替换器
│       ├── PremainAgent.java     # premain 静态入口 + 能力探测
│       ├── DynamicAgent.java     # agentmain 动态入口 + retransform
│       └── AttachLoader.java     # Attach API 客户端工具
├── native/jvmti_agent.c          # JVMTI native agent 示例
├── images/                       # 4 张原理配图（PNG）
└── output/                       # 真实运行输出（本地 + Linux 服务器）
```

## 快速开始

### 1. 构建

```bash
./build.sh
# 服务器若 java 不在 PATH：
JAVA_HOME=/opt/jdk/jdk-21.0.2 ./build.sh
```

产出 `build/jars/` 下三个 jar：`app.jar` / `premain-agent.jar` / `dynamic-agent.jar`。

### 2. 基线（无 agent）

```bash
java -cp build/jars/app.jar demo.BusinessApp 3
# 输出 APP_CALL_1=Hello from v1 ...
```

### 3. 静态 premain 增强

```bash
java -javaagent:build/jars/premain-agent.jar=trace-arg -cp build/jars/app.jar demo.BusinessApp 3
# transformer 命中 demo/Greeting，输出变成 Hello from v2
```

### 4. 动态 attach + retransform

终端 A：启动常驻应用（Linux）：

```bash
setsid java -cp build/jars/app.jar demo.BusinessApp 120 > app.log 2>&1 < /dev/null & disown
# 记下日志里的 BUSINESS_PID
```

终端 B：attach 并加载动态 agent：

```bash
java --add-modules jdk.attach -cp build/classes agent.AttachLoader list
java --add-modules jdk.attach -cp build/classes agent.AttachLoader load <pid> \
  "$(pwd)/build/jars/dynamic-agent.jar" linux-dyn-arg
```

观察终端 A 的日志：attach 前 `Hello from v1`，attach 后变为 `Hello from v2`，PID 不变——这就是 `retransformClasses` 对已加载类生效的直接证据。JDK 21 会在 stderr 打印动态加载警告，属预期行为（见博客 2.4 节）。

### 5. JVMTI native agent（可选，需 gcc）

```bash
gcc -shared -fPIC -I$JAVA_HOME/include -I$JAVA_HOME/include/linux \
    -o build/libjvmti_agent.so native/jvmti_agent.c
java -agentpath:"$(pwd)/build/libjvmti_agent.so=trace" -cp build/jars/app.jar demo.BusinessApp 2
# 观察 Agent_OnLoad -> VMInit -> VMDeath -> Agent_OnUnload 的生命周期日志
```

## output/ 里的实测输出

| 文件 | 内容 |
|---|---|
| `baseline.txt` / `linux-baseline.txt` | 无 agent 基线，输出 v1 |
| `premain-static.txt` / `linux-premain.txt` | 静态 premain 增强，输出 v2 |
| `dynamic-app.txt` | 本地 Windows 动态 attach 完整日志 |
| `linux-dynamic-attach.txt` | Linux 服务器动态 attach 完整日志（含 JDK 21 警告原文） |
| `linux-jvmti.txt` | JVMTI native agent 生命周期日志 |

所有输出均为真实执行结果，未做手工修饰；竞态/时序类信息（PID、时间戳、对象地址）每次运行不同属正常现象。

## 注意事项与边界

1. `ClassFilePatcher` 只支持**等长 UTF8 常量替换**，用于教学演示；生产请用 ASM/ByteBuddy/Javassist。
2. `getObjectSize` 返回的是**浅层近似大小**，不含引用对象，跨 JVM 实现不可比。
3. HotSpot 禁止 self-attach，attach 客户端必须是独立进程；Linux 还需保证 `/tmp/.attach_pid<pid>` 权限与 uid 一致。
4. 动态加载 agent 时 JDK 21 打印 WARNING，未来版本可能默认禁止，生产建议静态注入。
5. 验证脚本涉及的内网 IP 仅作为实测环境记录，仓库**不含任何凭据或密码**。

## 参考规范

- Java SE 21 `java.lang.instrument` 包与 `Instrumentation` / `ClassFileTransformer` API
- Java SE 21 `com.sun.tools.attach.VirtualMachine` API
- JVM Tool Interface (JVMTI) 21.0.0 规范
- The Java Virtual Machine Specification, Java SE 21（class 文件格式）

---

# 关于作者

> 源码猿（master336）—— 一个把「踩过的坑」写成「别人脚下的路」的技术作者。

## 一句话介绍

**源码猿（master336）**，现就职于**某公司**，担任**高级技术架构师 / 产品售前专家**（腾讯云开发者社区认证）。长期深耕 Java 后端与分布式架构，近年将主要精力投向 **AI Agent、大模型私有化部署与工程化落地**，坚持用「能跑通、可复现、讲原理」的标准写每一篇文章。

## 身份与平台

| 平台 | 主页 | 身份 / 荣誉 |
| --- | --- | --- |
| CSDN 博客 | [master336.blog.csdn.net](https://master336.blog.csdn.net) | 人工智能领域**新星创作者**，原力等级 **298**，累计获赞 **461** 次、评论 **86** 条 |
| 腾讯云开发者社区 | [cloud.tencent.com/developer/user/1558800](https://cloud.tencent.com/developer/user/1558800) | 认证作者 · 某公司｜高级技术架构师、产品售前专家 |

## 技术视野

作者的写作版图横跨「从底层到应用、从传统工程到 AI 原生」的完整链路：

- **后端与架构**：Java、Spring / SpringBoot / SpringCloud、微服务架构、Maven
- **数据与存储**：MySQL、Redis、PostgreSQL、Greenplum、GaussDB、ETL 与大数据处理
- **运维与基础设施**：Linux、Nginx、操作系统、网络协议（TCP/UDP、HTTP/HTTPS、OSI 七层模型）、RabbitMQ
- **前端与客户端**：JavaScript、CSS、Vue.js、HTML、Android、微信小程序
- **AI 与智能化**：机器学习、NLP、图像处理、数据分析、AIGC
- **AI 工程化（近期主线）**：AI Agent 架构与多智能体协同、Ollama / ComfyUI 私有大模型部署、MCP 协议、Skill 资产化、大模型评测与上下文召回

## 写作风格

不同于「Hello World 式」的速食教程，作者的文章有三个鲜明特点：

1. **讲透原理** —— 不满足于告诉你「怎么做」，更在意解释「为什么这么做」；
2. **给出可落地的工程** —— 完整目录结构、核心代码、硬件选型、避坑清单，拿来就能改；
3. **有数据、有出处** —— 明确区分哪些是实测、哪些是预测、哪些不可横向比较，拒绝拍脑袋结论。

近期在腾讯云开发者社区连续产出《用 CodeArts 把一个自托管云相册真正做完》《Ollama 私有大模型部署与生态配置完全指南》《从零构建 AI Agent：一份写给工程师的深度开发指南》《一次讲透 HTTP 与 HTTPS》等长文，几乎保持日更节奏。

## 联系方式

- CSDN：[https://master336.blog.csdn.net](https://master336.blog.csdn.net)
- 腾讯云开发者社区：[https://cloud.tencent.com/developer/user/1558800](https://cloud.tencent.com/developer/user/1558800)

---

## ☕ 支持作者

看到这里，说明你已经陪我读到了文章的最后。

如果这些文字曾经帮你**少踩一个坑、少熬一个夜、少走一次弯路**，那它就是有价值的。写作这件事，靠的不只是兴趣，还有一台够用的机器、几个付费的实验环境、以及愿意花在查证与实测上的时间。

**你的每一份支持，都会变成下一篇文章里的一个真实实验、一次更深入的拆解。**

> 不用有压力 —— 一杯咖啡的钱，就足够让我开心很久。
> 当然，一个点赞、一条评论、一次转发，同样是最好的鼓励。

### 打赏渠道

<div align="center">

| 微信支付 | 支付宝 |
| :---: | :---: |
| ![微信支付二维码](images/wx.png) | ![支付宝二维码](images/zfb.jpg) |
| *推荐使用微信支付* | *支持信用卡 / 花呗付款* |

</div>

### 不打烊的支持方式

如果不方便打赏，下面这些同样珍贵：

- 👍 **点赞** —— 让更多人看到这篇内容
- ⭐ **收藏** —— 下次要用时能第一时间找到
- 💬 **评论** —— 你的问题常常是下一篇选题的起点
- 🔗 **转发** —— 把有用的东西分享给需要的朋友

感谢每一位读到这里的人。我们下篇文章见。

---

*Made with ❤️ by 源码猿（master336）*
