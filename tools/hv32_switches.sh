#!/system/bin/sh
# 单独控制 hvr.render.* 开关，做隔离实验
R() { if command -v resetprop >/dev/null 2>&1; then resetprop "$1" "$2"; else setprop "$1" "$2"; fi }
case "$1" in
  distoff) R hvr.render.distortion 0; R hvr.render.dispersion 0; echo "distortion=0 dispersion=0" ;;
  diston)  R hvr.render.distortion 1; R hvr.render.dispersion 1; echo "distortion=1 dispersion=1" ;;
  show)    for k in hvr.render.distortion hvr.render.dispersion hvr.render.atw hvr.render.apprender \
                   hvr.render.framemtp hvr.render.avgmtp hvr.render.delay hvr.render.timecost hvr.render.swap; do
             printf "%-26s = %s\n" "$k" "$(getprop $k)"
           done ;;
esac
