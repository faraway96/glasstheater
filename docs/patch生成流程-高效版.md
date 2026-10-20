# Monado patch 生成与验证流程（高效版）

> 背景：早期每次改动都要 `git archive a6d31c6 | tar -x` 重建整棵 Monado 树
> （29M，几分钟），再 `git init` + `git add -A` 建临时基线（曾误加 2029 个文件）。
> 现改为一棵树三个 commit，最慢操作 0.3 秒。

## 树与分支拓扑

工作树：`/storage/emulated/0/Aicode/Vrglass_re/monado_study/monado`
（`git` 目录仅 6.7M，源头 fixed 在 upstream `a6d31c6`）

```
a6d31c6  baseline-clean   上游干净树，绝不在此分支上改文件
   │
   ├── allinone            + 整合 patch（27 文件 / 2038 行）
   │      │
   │      └── full-work    + P10b（遥控器驱动，4 文件）
```

| 分支 | 内容 | 用途 |
|---|---|---|
| `baseline-clean` | `a6d31c6` 原样 | patch 的绝对零点 |
| `allinone` | 干净 + `glasstheater-all-in-one.patch` | P10b 的前置状态 |
| `full-work` | allinone + P10b | 当前完整功能 |

## 常用命令

```sh
cd /storage/emulated/0/Aicode/Vrglass_re/monado_study/monado

# 生成 P10b（0.3 秒）
git diff allinone full-work -- \
  src/xrt/drivers/CMakeLists.txt \
  src/xrt/drivers/android/android_prober.c \
  src/xrt/drivers/android/cv10_ctrl.c \
  src/xrt/drivers/android/cv10_ctrl.h > /path/p10.patch

# 生成整合 patch
git diff baseline-clean allinone > /path/all-in-one.patch

# 切换状态（0.4 秒，旧流程要几分钟）
git checkout allinone     # P10b 前置
git checkout full-work    # 完整
git checkout baseline-clean -- .   # 只重置文件，不切分支

# 改完文件后回写提交
git add <具体路径>          # 绝不用 git add -A
git commit --amend -m "..."
```

或直接用封装脚本：

```sh
sh /storage/emulated/0/Aicode/glasstheater-xr-ci/xr/tools/xrpatch.sh gen-p10
sh .../xrpatch.sh gen-all
sh .../xrpatch.sh check      # 校验分层：P10b 必须恰好 4 文件
sh .../xrpatch.sh clean
```

## 为什么必须用 `git diff <base> <target> -- <path>`

前几次失败都源于「同一文件被多个 patch 反复修改」：

- `cv10_hmd.c` 被 p2/p3b/p3e/p8 改过 4 次
- `src/xrt/drivers/CMakeLists.txt` 被整合 patch 和 P10b 各加一行

用「树 A vs 树 B」的 diff 生成，天然保证 patch 的前置状态正确；
用「文件 A vs 文件 B」直接 `diff -u` 则极易锚错上下文（曾导致 `patch does not apply`）。

## 生成后的强制校验（缺一不可）

1. **干净树顺序应用**
   ```sh
   git archive a6d31c6 | tar -x -C /tmp/v && cd /tmp/v
   patch -p1 < all-in-one.patch && patch -p1 < p10.patch   # 两个都必须 exit=0
   ```

2. **关键行 grep**（这次 device_type 报错就是漏了这步）
   ```sh
   grep -n "d->base.name = " src/xrt/drivers/android/cv10_ctrl.c
   grep -c "XRT_INPUT_GENERIC_" src/xrt/drivers/android/cv10_ctrl.c   # 必须 0
   ```

3. **语法检查**（本地无 NDK sysroot，用 stub 头；
   stub 集在 `/storage/emulated/0/Aicode/.gen/ctrlchk/stub`）
   ```sh
   clang -fsyntax-only -Wall -Wextra -Wno-unused-parameter -Wno-sign-compare \
     -nostdinc -idirafter $CLANG_INC \
     -I .gen/ctrlchk/stub -I .gen/ctrlchk/gen \
     -Isrc/xrt/include -Isrc/xrt/auxiliary \
     -Isrc/xrt/auxiliary/util -Isrc/xrt/auxiliary/math \
     src/xrt/drivers/android/cv10_ctrl.c
   ```
   注：`.gen/ctrlchk/gen/xrt/xrt_config_*.h` 是空壳（模拟 CMake 未定义态），
   正好对应 CI 上 `XRT_FEATURE_OPENXR_INTERACTION_KHR_GENERIC=OFF` 的真实形态。

4. **CI 断言本地预演**：把 workflow 里那段 `grep`/`test` 直接贴进 shell 跑一遍，
   不要等 CI 报错（一轮 20 分钟）。

## 注意事项

- `/sdcard` 挂载带 `noexec`：编译出的二进制和脚本要用 `sh xxx.sh` 或复制到
  `/data/data/com.dsharnessmobile.shell/files/home/` 再执行。
- 本地 clang 无 libc 头（`inttypes.h`/`stdarg.h` 等在 Termux 缺），
  必须 `-nostdinc` + stub；`stdarg.h`/`stddef.h` 用 `-idirafter <clang内置目录>`。
- 提交信息含 `"` 会破坏 shell 引号，一律 `git commit -F <文件>`。
- push 需要 `https://x-access-token:$TOKEN@github.com/...` + `-c credential.helper=`
  （token 在 `/storage/emulated/0/Aicode/.ghtok`）。
