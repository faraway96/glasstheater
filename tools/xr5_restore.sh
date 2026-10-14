#!/system/bin/sh
# XR-VERIFY5 实验收尾：还原系统刷新率模式为原值 1（标准）
settings put secure refresh_rate_mode 1
echo "refresh_rate_mode=$(settings get secure refresh_rate_mode)"
