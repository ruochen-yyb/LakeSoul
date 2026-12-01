# 修复 lakesoul-flink 打包脚本

## 背景

`lakesoul-flink-build.sh`（fix 提交 `bf3ff283` 引入）在打包环境执行时，第一步根目录 `mvn clean` 即失败：

```
[ERROR] Failed to execute goal on project lakesoul-io-java: Could not resolve dependencies for project com.dmetasoul:lakesoul-io-java:jar:3.0.0-SNAPSHOT
[ERROR] dependency: com.dmetasoul:lakesoul-common:jar:3.0.0-SNAPSHOT (compile)
[ERROR]         Could not find artifact com.dmetasoul:lakesoul-common:jar:3.0.0-SNAPSHOT
```

脚本目的：构建并本地 install `lakesoul-common`、`native-io/lakesoul-io-java`，再构建 `lakesoul-flink`（可选 spark）供运行环境使用；全程跳过测试，避免测试代码触发 `clean_meta_for_test` 清空元数据库。

## 排查结论

### 根因：reactor 级 `mvn clean` 在冷环境下必然失败

1. `lakesoul-io-java` 默认激活的 `native-dev` profile 把 `exec:exec (clean-native → cargo clean)` 绑定到 `clean` 阶段。
2. exec-maven-plugin 3.1.0 的 `exec` goal 声明 `requiresDependencyResolution=test`（已解包 plugin.xml 确认），执行前必须解析全部依赖。
3. `lakesoul-io-java` 依赖 `lakesoul-common:${revision}`。根目录 `mvn clean` 时 common 只执行了 clean、没有产物，Maven 回退到本地仓库；打包环境 `~/.m2` 没有该 SNAPSHOT，Maven Central 不托管 SNAPSHOT → `Could not find artifact` → `set -e` 终止。
4. 开发机上此前能通过，仅因 `~/.m2` 已有 2026-05-19 的本地 install 产物。日志中 `cargo clean` 输出 `Removed 0 files`、reactor 为 Spark 3.3，可确认打包环境为冷环境且使用未合入上游的代码。

### 原脚本的其它问题

- `native-dev` 路径下每个模块的 `mvn clean install` 都会 `cargo clean` 再从零 `cargo build --release`：common 的 clean 会擦掉 io-java 刚编好的 `.so`，反之亦然，等于两次全量 Rust release 编译。
- 末尾校验 `strings ... | grep -E 'clean metadata|meta_cleanup'` 在 release 产物中永远匹配不到，形同虚设。
- `jar tf ... | grep -i 'Test\.class'` 在无匹配时返回 1，`set -e` 下会让脚本以失败状态结束。

### 相关事实（用于校验设计）

- 根 pom `revision=3.0.0-SNAPSHOT`；无 `<repositories>`、无 settings 镜像 → SNAPSHOT 链路结构上不可能从云端拉取，只能来自本地 `mvn install`（`_remote.repositories` 标记 `>=`）。
- `~/.m2/.../3.0.0/`（非 SNAPSHOT）下的 common / io-java / flink / spark 为 Maven Central 下载（2026-01-28），其中 common jar 的 `liblakesoul_metadata_c.so` 仍含原始删库 SQL；任何解析 `3.0.0` 的构建或下游依赖都会拿到未修复版本。
- fix 标记 `数据无价` 仅存在于修复后的 `clean_meta_for_test`，在修复版 `.so` 中出现 3 次；`delete from discard_compressed_file_info` 等字符串在合法 DAO 中也出现，不能作为反向标记。
- `-Pcross-build` 会关闭 `activeByDefault` 的 `native-dev`，且 common / io-java 均无 `src/main/resources`，不会丢失资源；`help:active-profiles` 实测：加 `-Pcross-build` 仅 `cross-build` 激活，不加则 `native-dev` 激活。
- 上游 CI（`.github/workflows/maven-test.yml`、`native-build.yml`）即为 "cargo 一次构建两个 C crate → `mvn -Pcross-build`" 的流程，JDK 11。

## 设计

| 步骤 | 做法 | 理由 |
|---|---|---|
| 构建工具 | `MVN` 默认 `mvnd`（Maven Daemon），缺失时报错并给出安装方式；`MVN=mvn` 可回退 | 守护进程复用已预热的 JVM，省去每次 mvn 启动开销；模块链为线性（common → io-java → flink），`-T` 并行无收益，未加 |
| 0 预检 | 打印 `java -version`；JDK 主版本 > 17 则终止；检查 `cargo`、`protoc` | Scala 2.12.15 在 JDK 21+ 上报 `bad constant pool index`（JDK 25 实测）；`rust/proto/build.rs` 依赖系统 protoc |
| 1 清理 | 直接 `rm -rf` 各模块 `target`（含 Scala 增量缓存） | 不走 Maven reactor clean，避免 clean 阶段依赖解析 |
| 2 Rust | `cargo build --release --all-features -p lakesoul-metadata-c -p lakesoul-io-c` 一次构建 | 与上游 CI 一致，只编译一次 |
| 3/4 common、io-java | `"$MVN" clean install -Pcross-build -DskipTests -Dmaven.test.skip=true` | 关闭 native-dev，仅拷贝 `.so`；install 到本地仓库 |
| 5 flink（可选 spark） | `"$MVN" clean package -DskipTests -Dmaven.test.skip=true`，`BUILD_SPARK=1` 追加 spark | 从本地仓库解析 SNAPSHOT |
| 校验 | a) flink jar 无 `Test.class`；b) `liblakesoul_metadata_c.so` 含 `数据无价` ≥ 1，否则终止；c) `~/.m2` 中 common / io-java 的 `_remote.repositories` 命中 `>=`，否则终止 | 替换原无效校验，发布前硬性拦截未修复原生库与云端产物 |

## 实施

- 重写 `lakesoul-flink-build.sh`，保留原中文注释/步骤风格与 `set -e`；`REVISION`、`SCALA_VERSION` 从根 pom 读取，`MAVEN_REPO` 可用环境变量覆盖。
- `bash -n` 通过；Java 版本解析（8/11/17/25 样例）、pom 取值、`grep -c` 零匹配返回 0、`_remote.repositories` 正则、修复版 `.so` 标记计数均隔离验证通过。
- 打包环境首次实测在预检阶段终止（缺少 `protoc`，prost-build 0.14.3 无内置 protoc，`entity.proto` 为 proto3）：预检报错补充安装提示，并按 `.cargo/config.toml` 是否指定 clang 链接器条件检查 `clang` / `ld.lld`，避免到链接阶段才失败。
- 构建工具切换为 mvnd（默认，`MVN=mvn` 可回退）；本机 mvnd 1.0.6 + Maven 3.9.16 实测：`-Pcross-build` 下仅 `cross-build` 激活、不加 `-P` 则 `native-dev` 激活，与 mvn 行为一致。

## 验证方式

1. 打包环境前置：JDK 17（就绪）、`mvnd`（https://github.com/apache/maven-mvnd/releases）、`protoc`、Rust stable；因当前分支**未合入 origin/main**，`.cargo/config.toml` 仍要求 `clang` + `lld`，需安装（合入上游后不再需要）。
2. 执行 `./lakesoul-flink-build.sh`（需要 spark 时 `BUILD_SPARK=1 ./lakesoul-flink-build.sh`），预期五个步骤全部完成，三项校验通过。
3. 抽查 `~/.m2/repository/com/dmetasoul/lakesoul-common/3.0.0-SNAPSHOT/` 时间戳为本次构建，`_remote.repositories` 为 `>=`。

## 备注

- `origin/main` 领先 24 个提交（Spark 3.5.8、DataFusion 54、移除 clang/lld 链接配置等），`git merge-tree` 干跑无冲突，上游未触碰 `clean_meta_for_test`；本次未合入，属于独立决策。

## 状态变更记录

- [20261201-1735] 待开始 → 进行中：完成根因排查与脚本重写，语法与关键逻辑隔离验证通过，待打包环境实测
