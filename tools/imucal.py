#!/usr/bin/env python3
# imu.bin 离线标定:陀螺积分角 vs 加速度倾角变化 → 确定陀螺真实单位/刻度
# 帧格式(docs/03):60B, [16..27]=accel xyz(g), [32..43]=gyro xyz, [8..11]=sampleTime ns u32
import struct, math, sys

data = open('/storage/emulated/0/Aicode/Vrglass/imu.bin', 'rb').read()
n = len(data) // 60
print(f"帧数 {n}  ({n/956.0:.1f}s @956Hz)")

frames = []
for i in range(n):
    b = data[i*60:(i+1)*60]
    if b[0] != 0x01:
        continue
    ax, ay, az = struct.unpack_from('<fff', b, 16)
    gx, gy, gz = struct.unpack_from('<fff', b, 32)
    st, = struct.unpack_from('<I', b, 8)
    frames.append((st, ax, ay, az, gx, gy, gz))
print(f"ReportID1 帧 {len(frames)}")

# 采样时间单位判定:相邻帧 dt 分布
dts = [frames[i+1][0]-frames[i][0] for i in range(len(frames)-1) if frames[i+1][0] > frames[i][0]]
dts.sort()
med = dts[len(dts)//2]
print(f"sampleTime 中位步进 = {med}  → 若 ns: {med*1e-6:.3f}ms/帧({1e9/med:.0f}Hz)  若 µs: {med*1e-3:.3f}ms/帧({1e6/med:.0f}Hz)")

# 基本统计
rest = [f for f in frames if 0.95 < math.sqrt(f[1]**2+f[2]**2+f[3]**2) < 1.05]
print(f"准静止帧(|a|≈1) {len(rest)} ({100*len(rest)/len(frames):.0f}%)")
if rest:
    gm = [math.sqrt(f[4]**2+f[5]**2+f[6]**2) for f in rest]
    gm.sort()
    print(f"静止 |gyro| 中位 = {gm[len(gm)//2]:.4f}(单位?) P95={gm[int(len(gm)*0.95)]:.4f}")
    am = [(f[1], f[2], f[3]) for f in rest]
    mx = sum(a[0] for a in am)/len(am); my = sum(a[1] for a in am)/len(am); mz = sum(a[2] for a in am)/len(am)
    print(f"静止 accel 均值 = ({mx:+.3f}, {my:+.3f}, {mz:+.3f})  → 重力主轴判定")

# 分段:准静止平台 vs 运动爆发;对每个运动段,主导陀螺轴积分 vs 加速度倾角变化
def tilt(f):   # 姿态倾角:重力方向偏离竖直的总角(asin 分量)
    return math.degrees(math.atan2(math.sqrt(f[1]**2+f[3]**2), f[2]))  # 相对 +y 的倾角

def pitch(f):  # 绕 x 的俯仰( Established: gx>0=抬头, 抬头→az 负)
    return math.degrees(math.atan2(-f[3], math.sqrt(f[1]**2+f[2]**2)))

def rollx(f):  # 绕 z 的滚转(gz>0=向左歪, 歪→ax 正)
    return math.degrees(math.atan2(f[1], math.sqrt(f[2]**2+f[3]**2)))

W = 48  # 1/20s 窗
wins = []
for i in range(0, len(frames)-W, W):
    w = frames[i:i+W]
    am = (sum(f[1] for f in w)/W, sum(f[2] for f in w)/W, sum(f[3] for f in w)/W)
    gm = (sum(f[4] for f in w)/W, sum(f[5] for f in w)/W, sum(f[6] for f in w)/W)
    gmag = math.sqrt(sum(c*c for c in gm))
    wins.append((i, am, gm, gmag))

print("\n== 运动段分析(主导轴单轴爆发:陀螺积分 vs 加速度倾角差)==")
seg_start = None
for k in range(1, len(wins)):
    moving = wins[k][3] > 8.0   # >8 单位/s 视为运动
    if moving and seg_start is None:
        seg_start = k
    elif not moving and seg_start is not None:
        # 段 [seg_start..k):陀螺积分(梯形,原始单位·帧数/956)
        seg_frames = frames[wins[seg_start][0]:wins[k][0]]
        dur = len(seg_frames)/956.0
        if dur < 0.15 or dur > 4.0:
            seg_start = None; continue
        gx_i = sum(f[4] for f in seg_frames)/956.0
        gy_i = sum(f[5] for f in seg_frames)/956.0
        gz_i = sum(f[6] for f in seg_frames)/956.0
        gi = (gx_i, gy_i, gz_i)
        gmag_i = math.sqrt(sum(c*c for c in gi))
        dom = max(range(3), key=lambda j: abs(gi[j]))
        # 段前后 0.3s 静止窗的加速度角
        pre = frames[max(0, wins[seg_start][0]-28):wins[seg_start][0]]
        post = frames[wins[k][0]:wins[k][0]+28]
        if len(pre) < 15 or len(post) < 15:
            seg_start = None; continue
        def avg(fs, fn):
            return sum(fn(f) for f in fs)/len(fs)
        if dom == 0:   # 绕 x:对照 pitch
            a0, a1 = avg(pre, pitch), avg(post, pitch)
            axis = 'x(pitch)'
        elif dom == 1: # 绕 y: yaw 无加速度参照 → 跳过(用总倾角变化参考)
            a0, a1 = avg(pre, tilt), avg(post, tilt)
            axis = 'y(yaw,仅参考)'
        else:          # 绕 z:对照 roll
            a0, a1 = avg(pre, rollx), avg(post, rollx)
            axis = 'z(roll)'
        acc_delta = a1 - a0
        print(f"  段@{wins[seg_start][0]/956:5.2f}s dur={dur:4.2f}s 主导{axis}: "
              f"陀螺积分 {gi[dom]:+7.1f}(单位·s) | 加速度角差 {acc_delta:+6.1f}° "
              f"→ 比例 {gi[dom]/acc_delta if abs(acc_delta)>3 else float('nan'):+.2f}")
        seg_start = None
print("\n判读:比例≈1 → 陀螺单位=°/s;≈0.0175 → rad/s;≈4/0.25 → 量程刻度差 ×4")
