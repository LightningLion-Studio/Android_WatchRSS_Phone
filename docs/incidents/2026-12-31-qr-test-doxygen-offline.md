# 离线准备手机二维码测试库时下载文档样式失败

## 影响与复现

2026-12-31 UTC，手机版 1.4.2-25（167）构建提交 `e6309564`。Linux 主机已装 Doxygen 1.18.0。只启用回环网络，在独立目录准备校验过的 ZXing-C++ 3.1.1 源包后，运行 `:app:testDebugUnitTest -PwatchrssTestProfile=full`。任务 `:app:prepareQrNativeTests` 在配置阶段失败，首次运行没有执行单元测试。该依赖只构建主机测试用的 JNI 库，正式 APK 此前已经生成。

## 已确认原因

上游 `docs/CMakeLists.txt` 在发现 Doxygen 后尝试下载 `doxygen-awesome-css`。隔离环境无法访问外网，CMake 报 `Build step for doxygen-awesome-css failed`。Gradle 的离线选项不控制 CMake 的文档下载。没有观察到手机端扫码故障。

## 恢复与验证

在本次临时目录的二维码测试 CMake 缓存设置 `CMAKE_DISABLE_FIND_PACKAGE_Doxygen:BOOL=ON`，重新配置并执行原测试命令。生成 `libzxingcpp_android.so` 成功，`PairingNativeCameraTest` 的五个用例全部通过，包括扫码样本、旋转、空白帧和相机帧释放。本机的标准单元测试任务按类隔离进程，共 429 个类、3,249 项。通过 3,245 项，跳过 4 项，失败和错误均为 0。未修改软件源码、解码库、手机安装包或系统工具，无独立产品修复提交。全新环境若安装了 Doxygen 并且仍断网，可能再次触发，重新设置上述临时构建选项即可。

过程记录在工作区 `.codex-tmp/phone-next-1231-release/phone/` 的 `unit-qr-doxygen.log`、`cmake-offline.log`、`unit.log` 和 `cases.tsv`。该签名包已[发布至官网](../phone-167.md)。没有发布主机测试库，未执行真实手机扫码。
