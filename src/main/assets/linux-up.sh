#!/system/bin/sh
# 本地 Linux 环境：完整挂载（A 方案，不依赖 Magisk 模块）
# 与 ChrootLinux 的 functions.sh 等价，幂等，可反复执行。

R=/data/local/linux/chroot-linux-ubuntu
BB=/data/adb/ksu/bin/busybox
[ -x "$BB" ] || BB=/data/adb/magisk/busybox
[ -x "$BB" ] || BB=$(command -v busybox 2>/dev/null)
[ -x "$BB" ] || { echo "找不到可用 BusyBox（已检查 KernelSU/Magisk 内置路径与 PATH）"; exit 1; }
[ -d "$R/usr/bin" ] || { echo "还没有 rootfs，请先点「部署 Ubuntu」"; exit 1; }

SDK=$(getprop ro.system.build.version.sdk 2>/dev/null)
is_mounted() { $BB grep -q " $1 " /proc/mounts; }

mkdir -p "$R/dev" "$R/proc" "$R/sys" "$R/run" "$R/tmp" \
         "$R/system" "$R/sdcard" "$R/data" "$R/linkerconfig" "$R/storage/emulated/0"
chmod 1777 "$R/tmp" 2>/dev/null

# ---- /dev ----
if ! is_mounted "$R/dev"; then
    $BB mount -t tmpfs tmpfs "$R/dev" || { echo "/dev 挂载失败"; exit 1; }
fi
for n in "null c 1 3" "zero c 1 5" "random c 1 8" "urandom c 1 9" "tty c 5 0" "ptmx c 5 2" "console c 5 1"; do
    set -- $n
    [ -e "$R/dev/$1" ] || mknod "$R/dev/$1" $2 $3 $4 2>/dev/null
done
chmod 666 "$R/dev/null" "$R/dev/zero" "$R/dev/random" "$R/dev/urandom" "$R/dev/tty" "$R/dev/ptmx" 2>/dev/null
chmod 600 "$R/dev/console" 2>/dev/null
mkdir -p "$R/dev/pts" "$R/dev/shm"
is_mounted "$R/dev/pts" || $BB mount -t devpts devpts "$R/dev/pts"
is_mounted "$R/dev/shm" || $BB mount -t tmpfs tmpfs "$R/dev/shm"

# ---- /proc /sys /run ----
is_mounted "$R/proc" || $BB mount -t proc proc "$R/proc"
is_mounted "$R/sys" || $BB mount -t sysfs sys "$R/sys"
is_mounted "$R/run" || $BB mount -t tmpfs tmpfs "$R/run"

# ---- Android 只读分区 ----
is_mounted "$R/system" || $BB mount -r -o bind /system "$R/system"
[ -d /vendor ] && { is_mounted "$R/vendor" || $BB mount -r -o bind /vendor "$R/vendor"; }
[ -d /odm ] && { is_mounted "$R/odm" || $BB mount -r -o bind /odm "$R/odm"; }
for p in system_ext product; do
    [ -d "/$p" ] || continue
    mkdir -p "$R/$p"
    is_mounted "$R/$p" || $BB mount -r -o bind "/$p" "$R/$p"
done
[ -d /linkerconfig ] && { is_mounted "$R/linkerconfig" || $BB mount -o bind /linkerconfig "$R/linkerconfig"; }

# ---- APEX ----
if [ -n "$SDK" ] && [ "$SDK" -ge 29 ] 2>/dev/null; then
    for f in /apex/*; do
        b=$($BB basename "$f")
        mkdir -p "$R/apex/$b"
        is_mounted "$R/apex/$b" || $BB mount --rbind "$f" "$R/apex/$b" 2>/dev/null
    done
fi

# ---- /data 子目录：应用目录只读，交换目录可写 ----
for sub in app app-lib app-private data user user_de; do
    [ -d "/data/$sub" ] || continue
    mkdir -p "$R/data/$sub"
    if ! is_mounted "$R/data/$sub"; then
        if $BB mount -o bind "/data/$sub" "$R/data/$sub" 2>/dev/null; then
            $BB mount -o remount,ro,bind "$R/data/$sub" 2>/dev/null \
                || $BB mount -o remount,bind,ro "$R/data/$sub" 2>/dev/null
        fi
    fi
done
for sub in media local/tmp; do
    [ -d "/data/$sub" ] || continue
    mkdir -p "$R/data/$sub"
    is_mounted "$R/data/$sub" || $BB mount -o bind "/data/$sub" "$R/data/$sub" 2>/dev/null
done

# ---- 存储 ----
if [ -d /storage/emulated/0 ]; then
    is_mounted "$R/sdcard" || $BB mount -o bind /storage/emulated/0 "$R/sdcard" 2>/dev/null
    is_mounted "$R/storage/emulated/0" || $BB mount -o bind /storage/emulated/0 "$R/storage/emulated/0" 2>/dev/null
fi

# ---- 网络与主机名 ----
mkdir -p "$R/etc"
[ -s "$R/etc/resolv.conf" ] || printf 'nameserver 223.5.5.5\nnameserver 8.8.8.8\n' > "$R/etc/resolv.conf"
printf '127.0.0.1 localhost linux\n::1 localhost ip6-localhost ip6-loopback\n' > "$R/etc/hosts"

# ---- apt 镜像链：精简 minbase 没有 ca-certificates，https 握手必失败，所以只用 http ----
APT="apt-get -o Acquire::http::Timeout=20 -o Acquire::Retries=4 -o Acquire::ForceIPv4=true"

# 在 chroot 内跑一段 sh。env -i 会清空环境，所以 APT 要显式经 env 传进去，
# 不能指望外面 export 的变量（chroot 的 sh -c 里用 $APT 即可，别再重复定义）。
apt_in() {
    $BB chroot "$R" /usr/bin/env -i \
        PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
        HOME=/root LC_ALL=C DEBIAN_FRONTEND=noninteractive \
        "APT=$APT" \
        /bin/sh -c "$1"
}

apt_write_src() {
    {
        echo "deb $1 noble main restricted universe multiverse"
        echo "deb $1 noble-updates main restricted universe multiverse"
        echo "deb $1 noble-security main restricted universe multiverse"
    } > "$R/etc/apt/sources.list"
}

# 索引真校验：apt-get update 部分失败时退出码仍可能是 0，所以同时看 lists 和候选版本
index_ok() {
    apt_in 'ls /var/lib/apt/lists/*_Packages* >/dev/null 2>&1 \
        && apt-cache policy ca-certificates | grep -q "Candidate: [0-9]"'
}

apt_ready() {
    mkdir -p "$R/etc/apt" "$R/var/log" \
             "$R/var/lib/apt/lists/partial" "$R/var/cache/apt/archives/partial"
    [ -s "$R/etc/resolv.conf" ] \
        || printf 'nameserver 223.5.5.5\nnameserver 8.8.8.8\n' > "$R/etc/resolv.conf"
    for mirror in \
        "http://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/" \
        "http://mirrors.aliyun.com/ubuntu-ports/" \
        "http://mirrors.ustc.edu.cn/ubuntu-ports/" \
        "http://ports.ubuntu.com/ubuntu-ports/"
    do
        echo "  → apt 源：$mirror"
        apt_write_src "$mirror"
        # 每换一个镜像先清旧索引，否则上一个源的残留会让校验假通过
        rm -rf "$R"/var/lib/apt/lists/* 2>/dev/null
        mkdir -p "$R/var/lib/apt/lists/partial"
        apt_in '$APT update' >>"$R/var/log/apt-bootstrap.log" 2>&1
        if index_ok; then
            echo "  ✓ 索引可用：$mirror"
            APT_MIRROR="$mirror"
            export APT_MIRROR
            return 0
        fi
        echo "  ✗ 这个源没拿到索引，换下一个"
    done
    echo "所有镜像都拿不到索引，检查网络/DNS"
    return 1
}

# 单批安装：失败重试 3 次，单批失败不终止整体流程
apt_install_batch() {
    _pkgs="$*"
    _try=1
    while [ "$_try" -le 3 ]; do
        echo "  安装 $_pkgs（第 $_try/3 次）…"
        if apt_in "\$APT install -y --no-install-recommends $_pkgs" \
                >>"$R/var/log/apt-bootstrap.log" 2>&1; then
            echo "  ✓ $_pkgs 完成"
            return 0
        fi
        echo "  ✗ $_pkgs 失败（第 $_try/3 次）"
        _try=$((_try + 1))
        sleep 2
    done
    echo "  ！$_pkgs 三次都没装上，继续后面的步骤"
    return 1
}

# ---- PATH：Ubuntu 24.04 的 /etc/profile 不再设 PATH，登录 shell 会找不到命令 ----
if [ -f "$R/etc/profile" ]; then
    grep -q 'A方案 PATH 修复' "$R/etc/profile" 2>/dev/null \
        || sed -i '1i # A方案 PATH 修复\nexport PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin' "$R/etc/profile"
fi
mkdir -p "$R/etc/profile.d"
printf 'export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\n' > "$R/etc/profile.d/00-path.sh"

echo "挂载完成"

# ---- 依赖：缺 python3 就自动配 apt 源并装（minbase 底包默认没有 python3）----
mkdir -p "$R/var/log"
if $BB chroot "$R" /bin/sh -c 'command -v python3' >/dev/null 2>&1; then
    echo "python3 已就绪，跳过依赖安装"
else
    echo "缺少 python3，自动安装依赖（需要联网，首次约几十秒）…"
    if apt_ready; then
        echo "当前镜像：${APT_MIRROR:-未知}"
        apt_install_batch ca-certificates
        apt_install_batch python3
        apt_install_batch python3-pip || true
        if $BB chroot "$R" /bin/sh -c 'command -v python3' >/dev/null 2>&1; then
            echo "python3 安装完成"
        else
            echo "python3 还是没装上，工具箱可能起不来（日志 $R/var/log/apt-bootstrap.log）"
        fi
    else
        echo "依赖安装跳过：没拿到 apt 索引（详见 $R/var/log/apt-bootstrap.log）"
    fi
fi

# ---- 工具箱 ----
mkdir -p "$R/var/log"
if $BB nc -z 127.0.0.1 38977 >/dev/null 2>&1; then
    echo "工具箱已在运行 (:38977)"
elif [ -f "$R/opt/jjtools/server.py" ]; then
    # 启动前按 pidfile 清残留：不用 pkill -f（chroot 不隔离 PID，
    # 会误伤宿主上命令行含 server.py 的无关进程，也会匹配到自己的 sh -c）
    OLD=$(cat "$R/run/jjtools.pid" 2>/dev/null)
    if [ -n "$OLD" ] && $BB grep -q server.py "/proc/$OLD/cmdline" 2>/dev/null; then
        kill -9 "$OLD" 2>/dev/null
        sleep 1
    fi
    mkdir -p "$R/run"
    $BB chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/root \
        /bin/sh -c 'cd /opt/jjtools && nohup python3 server.py >>/var/log/jjtools.err 2>&1 & echo $! > /run/jjtools.pid'
    sleep 3
    if $BB nc -z 127.0.0.1 38977 >/dev/null 2>&1; then
        echo "工具箱已启动 (:38977)"
    else
        echo "工具箱没起来，看 $R/var/log/jjtools.log（多半缺 python3）"
    fi
else
    echo "工具箱文件缺失，点「修复工具箱」"
fi

# ---- SSH（只在装了 openssh-server 时启动）----
if [ -x "$R/usr/sbin/sshd" ]; then
    SPORT=$($BB grep -E '^[[:space:]]*Port[[:space:]]+' "$R/etc/ssh/sshd_config" 2>/dev/null | $BB awk '{print $2}' | head -1)
    [ -n "$SPORT" ] || SPORT=2222
    if $BB nc -z 127.0.0.1 "$SPORT" >/dev/null 2>&1; then
        echo "SSH 已在运行 (: $SPORT)"
    else
        $BB chroot "$R" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root \
            /bin/sh -c "mkdir -p /run/sshd /var/run/sshd && /usr/sbin/sshd -p $SPORT -E /var/log/sshd.log" 2>/dev/null
        sleep 1
        if $BB nc -z 127.0.0.1 "$SPORT" >/dev/null 2>&1; then
            echo "SSH 已启动 (: $SPORT)"
        else
            echo "SSH 没起来，看 $R/var/log/sshd.log"
        fi
    fi
fi

# ---- MaiBot（本地 Python 实例；看门狗脚本每次开机重写，内容随 APK 走）----
if [ -x "$R/opt/maibot/venv/bin/maibot" ]; then
    mkdir -p "$R/var/log"
    cat > "$R/opt/maibot/supervise.sh" <<'MAIBOT_WD'
#!/bin/sh
# 存活判据：/proc/net/tcp 里 8001 的十六进制端口 0x1F41，不依赖 ss/pgrep。
PORT_HEX="1F41"
LOG=/var/log/maibot-run.log
WD=/var/log/maibot-watchdog.log
cd /opt/maibot/instance || exit 1
listening() { grep -qi ":$PORT_HEX " /proc/net/tcp /proc/net/tcp6 2>/dev/null; }
# 宿主被强杀时它的插件 runner 会变成孤儿，继续按 5 秒重连，
# 跟新宿主的 runner 抢同一条桥，形成握手风暴。拉起前先清干净。
kill_stale() {
    for p in /proc/[0-9]*; do
        pid=${p#/proc/}
        [ "$pid" = "$$" ] && continue
        cmd=$(tr '\0' ' ' < "$p/cmdline" 2>/dev/null)
        case "$cmd" in
            *supervise.sh*) continue ;;
            *maibot*|*src.host*|*src.runtime*|*plugin_runtime/runner_main*) kill -9 "$pid" 2>/dev/null ;;
        esac
    done
}
kill_stale
while true; do
    if ! listening; then
        echo "[watchdog] $(date '+%F %T') 8001 不在听，清理残留并拉起宿主" >> "$WD"
        kill_stale
        sleep 1
        /opt/maibot/venv/bin/python /opt/maibot/venv/bin/maibot run >> "$LOG" 2>&1 &
        sleep 40
    fi
    sleep 20
done
MAIBOT_WD
    chmod 755 "$R/opt/maibot/supervise.sh"
    if $BB nc -z 127.0.0.1 8001 >/dev/null 2>&1; then
        echo "MaiBot 已在运行 (:8001)"
    else
        $BB chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/root \
            /bin/sh -c 'nohup /bin/sh /opt/maibot/supervise.sh >>/var/log/maibot-watchdog.log 2>&1 & echo $! > /run/maibot-watchdog.pid'
        sleep 2
        echo "MaiBot 看门狗已拉起（首次启动约 40 秒）"
    fi
fi
