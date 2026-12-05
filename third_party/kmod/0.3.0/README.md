# kmod loader 0.3.0（release）· arm64-v8a

从 **kmod installer v0.1.0** 的 APK 里抽出来的 release 版加载器。
installer 自己也是这么打的包（`installer/build.ps1` 把 `stage-release\libkmod.so`、
`stage-release\libkmodcore.so` 拷进 `assets/`），所以这里拿到的就是官方的 0.3.0 正式版产物，
版本号与 KARDS 1.61.27596（UE 5.6 / arm64）对得上。

| 文件 | 大小 | SHA-256（前 16） |
|---|---|---|
| `libkmod.so` | 30,936 B | `C33555CEE3942C6B…` |
| `libkmodcore.so` | 3,403,856 B | `97AF9BB4EE5F97A7…` |

两个都是 `ELF aarch64`（`e_machine = 0xB7`）。没有 `libkmodmd7.so` —— 那是**开发版**的可选组件
（引擎布局检测器），正式版不带、也不需要。

## 来源

- 下载：`https://github.com/CCB-TEAM/KMod-Loader-Android/releases/download/installer-v0.1.0/kmod-installer-v0.1.0.apk`
- 大小 5,067,691 B
- SHA-256 `7dc087731da803674af5dfa3b5db02355b3ad7a68ecbe38b6bea43c7545660ca`（与 release 页公布的一致）
- 包内路径：`assets/libkmod.so`、`assets/libkmodcore.so`

## 用法

放进最终 APK 的 `lib/arm64-v8a/`：

```
lib/arm64-v8a/libkmod.so
lib/arm64-v8a/libkmodcore.so
```

然后在应用启动时 `System.loadLibrary("kmod")`（见 `PLAN.md` §1.2：用我们自己的
`Application` 子类加载，不改游戏的 `classes.dex`）。

## 许可

MIT，见 `LICENSE`。上游只发布源码，不发布补丁后的 APK；这里只保留独立的 `.so`，
不携带任何游戏内容。

升级 kmod 时替换本目录，并更新上表的版本号与校验值。
