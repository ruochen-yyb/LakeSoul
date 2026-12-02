#!/bin/bash
# 安全打包脚本 - 不包含任何测试代码
# 避免测试代码自动清理数据库
#
# 构建顺序：清理 → Rust 原生库(一次) → lakesoul-common(install) → native-io/lakesoul-io-java(install) → lakesoul-flink(package)
# 可选：BUILD_SPARK=1 时追加打包 lakesoul-spark
#
# 说明：
# - common / io-java 使用 -Pcross-build：关闭默认激活的 native-dev profile，Maven 只从 rust/target/release 拷贝 .so，
#   不再在 clean 阶段执行 cargo clean，也不再在 generate-resources 阶段重复触发 cargo build
# - 不在根目录执行 reactor 级 mvn clean：io-java 的 clean-native(exec:exec) 要求先解析依赖，
#   冷环境下 ~/.m2 尚无 lakesoul-common SNAPSHOT 会直接失败

set -e

echo "=== 安全打包流程 - 不包含任何测试代码 ==="
echo ""

REVISION=$(sed -n 's/.*<revision>\(.*\)<\/revision>.*/\1/p' pom.xml | head -1)
SCALA_VERSION=$(sed -n 's/.*<scala.version>\(.*\)<\/scala.version>.*/\1/p' pom.xml | head -1)
MAVEN_REPO="${MAVEN_REPO:-$HOME/.m2/repository}"
# 构建工具：默认 mvnd（Maven Daemon，守护进程复用已预热的 JVM，省去每次 mvn 的启动开销）；可用 MVN=mvn 覆盖
MVN="${MVN:-mvnd}"

# ---------- 0. 环境预检 ----------
echo "=== 环境预检 ==="
echo ""

java --version
# Scala 2.12.x 只能读取到 JDK 17 的 class 文件，更高版本会在编译期报 bad constant pool index
JAVA_MAJOR=$(java -version 2>&1 | head -1 | sed -E 's/.*"([0-9]+)(\.[0-9]+)*.*/\1/')
if [ "$JAVA_MAJOR" = "1" ]; then
    JAVA_MAJOR=8
fi
if [ "$JAVA_MAJOR" -gt 17 ]; then
    echo "错误: 当前 JDK 主版本为 ${JAVA_MAJOR}，Scala ${SCALA_VERSION} 不支持 JDK > 17，请切换到 JDK 11/17"
    exit 1
fi
if ! command -v "$MVN" >/dev/null 2>&1; then
    echo "错误: 缺少 ${MVN}"
    if [ "$MVN" = "mvnd" ]; then
        echo "  安装: https://github.com/apache/maven-mvnd/releases 下载 maven-mvnd-*-distribution.zip，解压后将 bin 加入 PATH（或 sdk install mvnd）；也可 MVN=mvn ./lakesoul-flink-build.sh 回退"
    fi
    exit 1
fi
"$MVN" --version
# rust/proto/build.rs 通过 prost-build 调用系统 protoc（Protocol Buffers 编译器，独立于 Rust 工具链）
for cmd in cargo protoc; do
    if ! command -v "$cmd" >/dev/null 2>&1; then
        echo "错误: 缺少 ${cmd}，Rust 原生库构建需要"
        if [ "$cmd" = "protoc" ]; then
            echo "  安装: apt-get install -y protobuf-compiler  或  yum install -y protobuf-compiler  (需 >= 3.x 以支持 proto3)"
        fi
        exit 1
    fi
done
cargo --version
protoc --version
# 当前 .cargo/config.toml 若指定 clang/lld 链接器，缺失时只会在编译后期的链接阶段才报错，这里提前拦截
if grep -q 'linker = "clang"' .cargo/config.toml 2>/dev/null; then
    for cmd in clang ld.lld; do
        if ! command -v "$cmd" >/dev/null 2>&1; then
            echo "错误: .cargo/config.toml 指定了 clang/lld 链接器，但缺少 ${cmd}"
            echo "  安装: apt-get install -y clang lld  或  yum install -y clang lld"
            exit 1
        fi
    done
fi
echo "revision=${REVISION}  scala=${SCALA_VERSION}  maven.local=${MAVEN_REPO}"
echo ""

# ---------- 1. 清理模块产物 ----------
echo "步骤 1/5: 清理模块产物 (直接删除 target，含 Scala 增量编译缓存)..."
echo ""
rm -rf lakesoul-common/target native-io/lakesoul-io-java/target lakesoul-flink/target
if [ "${BUILD_SPARK:-0}" = "1" ]; then
    rm -rf lakesoul-spark/target
fi
sleep 2

# ---------- 2. Rust 原生库 ----------
echo "步骤 2/5: 构建 Rust 原生库 (lakesoul-metadata-c + lakesoul-io-c，一次构建)..."
echo ""
# Cargo workspace 位置兼容：uzs-dev 已把 workspace 提到仓库根（根目录 Cargo.toml，.cargo/config.toml 设 target-dir=rust/target）；
# 其余分支 workspace 仍在 rust/。两种布局的产物都在 rust/target/release。
if [ -f Cargo.toml ]; then
    CARGO_WORKSPACE_DIR="."
elif [ -f rust/Cargo.toml ]; then
    CARGO_WORKSPACE_DIR="rust"
else
    echo "错误: 未找到 Cargo.toml（仓库根与 rust/ 均无），无法构建 Rust 原生库"
    exit 1
fi
echo "cargo workspace: ${CARGO_WORKSPACE_DIR}"
( cd "${CARGO_WORKSPACE_DIR}" && cargo build --release --all-features -p lakesoul-metadata-c -p lakesoul-io-c )
ls -la rust/target/release/liblakesoul_metadata_c.so rust/target/release/liblakesoul_io_c.so
echo ""

# ---------- 3. lakesoul-common ----------
echo "步骤 3/5: 构建 lakesoul-common 并 install 到本地仓库..."
cd lakesoul-common
"$MVN" clean install -Pcross-build -DskipTests -Dmaven.test.skip=true
cd ..

# ---------- 4. native-io/lakesoul-io-java ----------
echo ""
echo "步骤 4/5: 构建 native-io/lakesoul-io-java 并 install 到本地仓库..."
cd native-io/lakesoul-io-java
"$MVN" clean install -Pcross-build -DskipTests -Dmaven.test.skip=true
cd ../..

# ---------- 5. lakesoul-flink（可选 spark） ----------
echo ""
echo "步骤 5/5: 构建 lakesoul-flink (从本地仓库解析 lakesoul-common / lakesoul-io-java ${REVISION})..."
cd lakesoul-flink
"$MVN" clean package -DskipTests -Dmaven.test.skip=true
cd ..

if [ "${BUILD_SPARK:-0}" = "1" ]; then
    echo ""
    echo "步骤 5/5(续): 构建 lakesoul-spark..."
    cd lakesoul-spark
    "$MVN" clean package -DskipTests -Dmaven.test.skip=true
    cd ..
fi

echo ""
echo "=== 打包完成 ==="
echo ""
echo "验证步骤："
echo "1. 检查 JAR 包中不包含测试类（预期无输出）："
jar tf lakesoul-flink/target/lakesoul-flink-*.jar | grep -i 'Test\.class' | head -20 || true
echo ""

echo "2. 检查元数据原生库为修复版（clean_meta_for_test 不再删库；预期 fix 标记数 >= 1，否则终止）："
META_SO=lakesoul-common/target/classes/liblakesoul_metadata_c.so
IO_SO=native-io/lakesoul-io-java/target/classes/liblakesoul_io_c.so
ls -la "$META_SO" "$IO_SO"
MARK_COUNT=$(grep -a -c '数据无价' "$META_SO" || true)
echo "   fix 标记 '数据无价' 出现次数: ${MARK_COUNT}"
if [ "$MARK_COUNT" -eq 0 ]; then
    echo "   错误: liblakesoul_metadata_c.so 不是修复版（仍会清空元数据库），禁止发布！"
    exit 1
fi
echo ""

echo "3. 检查本地仓库中的 lakesoul-common / lakesoul-io-java 为本地 install 产物（预期各命中 1 行 '>='):"
for artifact in lakesoul-common lakesoul-io-java; do
    echo "   ${artifact}:"
    if ! grep -E "^${artifact}-${REVISION}\.jar>=" "${MAVEN_REPO}/com/dmetasoul/${artifact}/${REVISION}/_remote.repositories"; then
        echo "   错误: ${artifact} ${REVISION} 不是本地 install 产物，flink/spark 可能解析到云端版本"
        exit 1
    fi
done
echo ""
