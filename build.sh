#!/usr/bin/env bash
# 构建脚本：同时适用于本地 Git Bash(Windows) 与 Linux 服务器。
# 只依赖 JDK（javac / jar），不需要 Maven。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
BUILD="$ROOT/build"
SRC="$ROOT/src"
MF="$ROOT/manifests"

# 允许外部覆盖 JAVA_HOME，例如：JAVA_HOME=/opt/jdk/jdk-21.0.2 ./build.sh
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"
  JAR="$JAVA_HOME/bin/jar"
else
  JAVAC="javac"
  JAR="jar"
fi

CLEAN="${1:-all}"
if [ "$CLEAN" = "clean" ]; then
  rm -rf "$BUILD"
fi
mkdir -p "$BUILD/classes" "$BUILD/jars"

echo "[build] JDK javac: $($JAVAC -version 2>&1)"

# 1) 编译所有 Java 源码（Attach API 需要 jdk.attach 模块）
"$JAVAC" --add-modules jdk.attach -encoding UTF-8 -d "$BUILD/classes" \
  "$SRC/demo/Greeting.java" \
  "$SRC/demo/BusinessApp.java" \
  "$SRC/demo/SizeTarget.java" \
  "$SRC/agent/ClassFilePatcher.java" \
  "$SRC/agent/PremainAgent.java" \
  "$SRC/agent/DynamicAgent.java" \
  "$SRC/agent/AttachLoader.java"

# 2) 应用 jar（只要 demo 包，故意不包含 agent 类）
"$JAR" --create --file "$BUILD/jars/app.jar" -C "$BUILD/classes" demo

# 3) premain Agent jar（静态启动场景）
"$JAR" --create --file "$BUILD/jars/premain-agent.jar" --manifest "$MF/premain.mf" \
  -C "$BUILD/classes" agent

# 4) 动态 Agent jar（agentmain 场景；同时保留 Premain-Class 以演示双入口规范）
"$JAR" --create --file "$BUILD/jars/dynamic-agent.jar" --manifest "$MF/agentmain.mf" \
  -C "$BUILD/classes" agent

echo "[build] done."
echo "[build] jars:"
ls -l "$BUILD/jars"
