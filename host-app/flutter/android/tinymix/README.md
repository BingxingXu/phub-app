# Tiny Mix 双语朗读

在「我的 → 语音模型」下载 Tiny Mix 后选择女声或男声，角色也可单独指定。两者共用约 20.55 MiB 的 [announcers.onnx](https://huggingface.co/huyyxy/tiny-voca-mix/tree/dfde6144d25ba49da9a2f14e95dc0ea26dabf1b2/v0.3.0/best)。未下载仍可使用内置 LtVox。权重、生成的音频及构建缓存不进 Git。

## 维护

- 运行 Android 的 `bash prepare.sh`。已有 Sherpa AAR 时可单独运行 `python3 tinymix/prepare.py`。输入版本、URL 和 SHA-256 固定在脚本里。可设置 `PHUB_TINYMIX_CACHE` 指向离线缓存。清理 android/build 后需重新准备。PCRE2 静态链接，Flite 仅编入 CMU LTS 预测表，ONNX Runtime 复用 Sherpa 的动态库。
- `HostVoiceDownload.kt` 固定权重版本、长度和哈希，使用现有断点续传、校验和原子安装。切换模型时同步更改目录版本、符号顺序、输入输出、采样率与说话人 ID（男 0、女 1）。`HostOfflinePlayer.kt` 在合成线程获取和释放会话，`HostTinyMix.kt` 串行化 JNI 调用并共享一次加载。输出为 24 kHz 单声道浮点 PCM。
- `app/src/main/assets/tinymix` 中的 symbols 按 [Tiny Voca Mix 16cab1f](https://github.com/huyyxy/tiny-voca-mix/tree/16cab1f25c64ae92d0b62b39ed72bb806a33880c) 的 web/assets/announcers.json 排列。rules 来自 reading_rules.py 和 zh_text.py，补充了常见语境。每行用制表符分隔带调拼音和 PCRE2 模式，最后匹配的捕获组定位目标字。fixes 从 misaki_corrections.json 分阶段展平，偏移转换为 UTF-8 字节。修改后用同一组文本复测。许可文件在 assets/licenses/tinymix。
- 仅更新词典时在独立环境安装 pypinyin 0.55.0 和 misaki 0.9.4，运行 `python3 tinymix/lexicons.py`。两份词典必须保持 UTF-8 排序。中文按最长词组、上下文规则、变调和表层修正处理。英文优先匹配 terms 中的小写专名及 Misaki 标记，再查词典、缩写、组合词和 LTS。生词及同形异音词仍可能读错。数字逐位读，未做完整日期或金额转换。
- `frontend.cpp` 生成音素 ID 和重音，`adapt.cpp` 执行拼音转换、规则和英文预测。`tinymix-jni.cpp` 将长句拆到每段最多 90 个标记，使用两个 CPU 推理线程。设备端无需 Python 或 WebView。

## 真机回归

在 Android 目录用下列命令构建并安装独立沙盒。首次测试允许下载模型，去掉 `-e download true` 可只测已安装的包。可选 `-e save true` 会在测试应用 cache 写入 mix-说话人-序号.f32（从 0 开始，小端浮点数）。

```sh
./gradlew -PvoiceSandbox :app:assembleCommunityDebug :app:assembleCommunityDebugAndroidTest
adb install -r app/build/outputs/apk/community/debug/app-community-arm64-v8a-debug.apk
adb install -r app/build/outputs/apk/androidTest/community/debug/app-community-debug-androidTest.apk
adb shell am instrument -w -e download true -e class com.mydeepdesign.phub.HostOfflineVoiceTest#tinyMixOffline com.mydeepdesign.phub.community.voicetest.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s MixBench:I
```

测试文案见 app/src/androidTest/assets/tiny-mix.txt。日志依次为音色、句号索引、合成毫秒、采样点数、进程 PSS（KiB）。合成计时排除写文件和播放。逐句 PSS 采样不能代表瞬时峰值。测试同时验证非静音、有限采样值、重新加载及播放器回调。发音和语气需配合听评。

将测试名换为 `tinyMixRepeatedSessions` 可在已有模型的沙盒中复测同进程连续六次加载、合成和释放。用 `adb logcat -d -s MixCycles:I` 查看每轮合成后、释放一秒后和最后再空闲五秒的 PSS。该测试不强制 GC。
