# Gradle、Kore 与 MCFPP

## Gradle 插件

插件 ID 为 `moe.afox.mcfpm`，注册：`mcfpmResolve`、`mcfpmFetch`、`mcfpmVerify`、`mcfpmBundle`、`mcfpmPack`、每载荷 pack 任务、`mcfpmGenerateKoreBindings` 和 `mcfpmPublish`。

```kotlin
plugins {
    kotlin("jvm")
    id("moe.afox.mcfpm")
}

mcfpm {
    manifest.set(layout.projectDirectory.file("mcfpm.toml"))
    lockfile.set(layout.projectDirectory.file("mcfpm.lock"))
    consumerProfile.set("minecraft.datapack")
    payloads.register("main") {
        type.set("minecraft.datapack")
        classifier.set("datapack")
        source.set(tasks.named<Sync>("generateDatapack").map { it.destinationDir })
    }
}
```

配置阶段不访问网络、不写文件。任务只持有 Gradle Properties/files，支持 Configuration Cache；解析、打包和生成任务声明输出，pack/bindings 支持 Build Cache。仓库与 group binding 来自 `mcfpm.toml` 的 `[tool]` 配置。

## Kore

`KoreLockGraphAdapter` 从同一 `ResolvedGraph` 选择 `minecraft.datapack` 载荷，保留依赖顺序并生成不含机器路径的 `KoreDatapacks` 坐标源码。插件把生成目录接入 Kotlin/JVM `main` 或 KMP `commonMain`。Kore 侧继续拥有 `DataPackProvider`、隔离 Worker、bindings 探索/渲染、package prefix、aliases 与 JVM target；解析、下载、缓存、清单和 bundle 不应重复实现。

迁移步骤：删除 Kore 自有依赖解析与下载状态，将依赖写入 `mcfpm.toml`；令生成任务依赖 `mcfpmGenerateKoreBindings`；通过坐标向现有 Provider 提供缓存文件。Minecraft 版本从清单/锁图读取。

## MCFPP

`mcfpp-adapter` 按锁图加载顺序从 ZIP stream 读取 `bin.mclib`、`module.json` 与模块资源，不要求展开目录。`compiler.mcfpp.library` 可通过 `requires` 获取配对资源包；编译输出 registrar 可同时登记数据包、资源包和 MCFPP library。

`CurrentMcfppCompilerAdapter` 按 MCFPP `docs/library/compiler-bridge.md` §7–8 的正式 v1 契约加载 `top.mcfpp.api.library.LibraryCompilerApi`：`apiVersion()`、`capabilities()`、`openSession(Map)` 和 `compile(AutoCloseable)` 均为 public static，只交换 JDK 类型。SDK 继续输出 Java 17 字节码，不编译依赖 MCFPP jar；生产编译器运行要求 Java 21。ABI、format、semantics、runtimeAbi 或 Java 要求不匹配时返回 `MCFPM-MCFPP-001`。成功、失败和异常均关闭会话，保留编译诊断及清理异常。会话负责导入、绑定、输出和资源生命周期。

推荐入口从已安装、完整的 `FetchedGraph` 构造请求，复用 `ArtifactVerifier` 的摘要及信任检查，携带完整锁图与每个库的锁定版本/归档摘要；不会求解、联网或更新 lock。配对资源包、独立数据包、已受信 plugin 各自进入对应请求列表。缓存缺失、载荷顺序不完整或元数据不一致均在打开会话前失败。库资源路径严格使用 `datapack/<module-id>/data/...`。

```kotlin
val request = McfppDependencyAdapter(fetched).compilationRequest(
    projectDir.resolve("mcfpp.json"), trustStore,
)
if (request is McfpmResult.Success) {
    val result = CurrentMcfppCompilerAdapter().compile(request.value)
}
```

手工构造 `McfppCompilationRequest` 的调用方须提供已验证、已授权的元数据和文件。旧 `compile(config, libraries)` 在非空库列表下明确要求完整锁图，不虚构版本/摘要；空库入口仍可调用。`libraries()` 仍可独立读取载荷，结果携带真实锁定版本与摘要。

`jvm.plugin`（包括旧 MNI/JAR）须标记 executable 并通过 `ArtifactVerifier` 的包 ID + 签名指纹授权。正式编译路径将已校验路径交给编译器会话管理 loader；独立使用 `TrustedMcfppPluginLoader(trustStore, compilerApiParent)` 时传实际编译器公共 API loader，以 parent-first 共享 API 类型身份，返回的 URLClassLoader 由调用方关闭，宿主 parent 不关闭。拒绝插件夹带 `top.mcfpp.*` 类。旧 `includes`/`jars` 由 `McfppLegacyConfigInspector` 产生迁移 warning，发布验证必须拒绝未转换配置。

本模块的桥接测试使用契约 fixture。发行集成另已使用真实 SDK CLI、本地文件 Maven、生产 MCFPP fat JAR 完成 install → 移走作者源码 → 消费者编译，检查私有实现、静态资源与 lock 不变；该结果仅覆盖已执行的场景。可运行输入及步骤见相邻 MCFPP 仓库的 [作者/消费者样例](../../MCFPP/examples/libraries/README.md)。

本地开发先在 SDK 仓库执行 `:model:publishToMavenLocal :core:publishToMavenLocal :mcfpp-adapter:publishToMavenLocal`，MCFPP 再执行 `shadowJar`。SDK 当前使用 JDK 25 toolchain 构建并输出 Java 17 字节码；MCFPP 构建和执行要求 JDK 21，通过 runtimeOnly 装配 SDK core/adapter。两边的 `mcfpm.version` 必须一致。这些本地任务不向远程仓库发布。

### 从已安装项目读取依赖

要求不同 Kotlin 版本的宿主通过 runtimeOnly 和反射调用 Java 外观
`moe.afox.mcfpm.mcfpp.McfppInstalledProjectApi.prepare(Map<String,Object>): Map<String,Object>`。
该类为 public final，方法为 public static；公开签名和返回值仅含 JDK 类型，宿主不读取 SDK 的 Kotlin 元数据。

输入的 `configuration:Path` 和 `compilerApiParent:ClassLoader` 必需，后者须能看到实际 MCFPP `LibraryCompilerApi`。
可选路径为 `manifest:Path`（默认配置旁的 `mcfpm.toml`）、`lockfile:Path`（默认 manifest 旁的 `mcfpm.lock`）、
`cacheDirectory:Path`（默认 `~/.mcfpm/cache`）、`trustStore:Path`（默认 `~/.mcfpm/trust.toml`，与 CLI 一致）。
显式路径按调用进程的工作目录解析；建议传绝对路径。

```kotlin
val api = Class.forName("moe.afox.mcfpm.mcfpp.McfppInstalledProjectApi", true, integrationLoader)
val prepared = api.getMethod("prepare", Map::class.java).invoke(null, mapOf(
    "configuration" to projectDirectory.resolve("mcfpp.json"),
    "compilerApiParent" to compilerApiClass.classLoader,
)) as Map<*, *>
```

结果含 `success:Boolean`、`diagnostics:List<Map>`，成功时还含 `request:Map`。诊断项为
`code:String,severity:String,message:String,context:Map<String,String>`。`request` 与直接 adapter 调用共享唯一构建方法，
可以原样传给 MCFPP `LibraryCompilerApi.openSession(Map)`；它携带完整锁图、库、插件、资源包和数据包。
外观只准备请求，宿主仍负责调用 compile 和关闭 compiler session。

准备时复用 manifest/lock codec，核对必选直接依赖、锁定版本及所请求 features；manifest 明确声明的 Minecraft
目标须与锁图一致。只按锁中 source、SHA-256 和 size 离线读取 `ContentAddressedCache`，随后走原有
`McfppDependencyAdapter.compilationRequest` 的完整性和信任验证。不解析版本、不访问网络、不修改 lockfile；
缓存缺失或损坏时返回含 `mcfpm install` 的恢复诊断。SDK 的离线缓存读取仍会创建缓存锁并清除损坏对象。

此入口的测试覆盖本地缓存到 JDK 请求、lockfile 保持不变，以及缺缓存、摘要损坏和 manifest 不一致。
这些 SDK 测试使用编译器契约 fixture；上述真实本地 Maven 集成验证另覆盖生产 facade 和 CLI 的已安装依赖入口。发布库含中立 AST，消费点已知值继续参与编译器当前优化；新 reader 保持读取已发布旧格式，旧 reader 对不支持的新格式明确拒绝，未发布 Kryo 快照需重新导出。
