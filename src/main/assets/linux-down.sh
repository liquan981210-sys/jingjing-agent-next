#!/system/bin/sh
# 停止本地 Linux 环境：杀掉 chroot 内进程并卸载所有挂载（A 方案）
# 不动 rootfs 里的任何数据。

R=/data/local/linux/chroot-linux-ubuntu
BB=/data/adb/ksu/bin/busybox
[ -x "$BB" ] || BB=/data/adb/magisk/busybox
[ -x "$BB" ] || BB=$(command -v busybox 2>/dev/null)
[ -x "$BB" ] || { echo "找不到可用 BusyBox（已检查 KernelSU/Magisk 内置路径与 PATH）"; exit 1; }
[ -d "$R" ] || { echo "没有 rootfs"; exit 1; }

# 1) 停工具箱（按 pidfile 精确杀；不用 pkill -f：
#    chroot 不隔离 PID，-f 会扫到宿主上无关的 server.py，也会匹配自己的 sh -c）
P=$(cat "$R/run/jjtools.pid" 2>/dev/null)
if [ -n "$P" ] && $BB grep -q server.py "/proc/$P/cmdline" 2>/dev/null; then
    kill -9 "$P" 2>/dev/null
    echo "工具箱已停止 (pid $P)"
elif $BB nc -z 127.0.0.1 38977 >/dev/null 2>&1; then
    echo "工具箱在跑但没写 pidfile，交给下一步按 cwd 清理"
fi
rm -f "$R/run/jjtools.pid"

# 2) 杀掉 chroot 里的其它进程（cwd 在 $R 下面的）
for p in /proc/[0-9]*; do
    pid=${p#/proc/}
    cwd=$($BB readlink "$p/cwd" 2>/dev/null)
    case "$cwd" in
        "$R"|"$R"/*) kill -9 "$pid" 2>/dev/null ;;
    esac
done

# 3) 卸载：按挂载深度逆序，多轮重试（刚被杀的进程可能还占着引用）
n=0
while [ $n -lt 4 ]; do
    list=$($BB awk -v p="$R" 'index($2, p) == 1 { print length($2), $2 }' /proc/mounts 2>/dev/null \
            | sort -rn | cut -d' ' -f2-)
    [ -z "$list" ] && break
    for mp in $list; do
        $BB umount -l "$mp" 2>/dev/null || $BB umount "$mp" 2>/dev/null
    done
    n=$((n + 1))
    sleep 2
done

left=$($BB awk -v p="$R" 'index($2, p) == 1' /proc/mounts 2>/dev/null | wc -l)
if [ "$left" = "0" ]; then
    echo "已停止，挂载全部清理"
else
    echo "仍有 $left 个挂载点未卸载（被占用时重启可解）"
fi
