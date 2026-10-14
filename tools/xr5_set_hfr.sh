#!/system/bin/sh
# XR-VERIFY5 实验用：临时把系统刷新率模式切到「高」（120Hz）
# 原值 refresh_rate_mode=1（标准/60Hz），测毕需还原为 1
settings put secure refresh_rate_mode 2
echo "refresh_rate_mode=$(settings get secure refresh_rate_mode)"
