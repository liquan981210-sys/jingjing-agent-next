package fun.sdansku.jingjing;

import android.content.Context;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 中央房间注册表（对标 MaiBot 的 Heartflow）。
 *
 * <p>全仓库只在这里创建 {@link RoomSession}：同一个 scope 永远只对应一个对象，
 * 生命周期（创建、淘汰、一键清理）都由这里管。上限 {@link #MAX_ROOMS} 个房间，
 * 超出时淘汰最久未活跃的；淘汰只清内存对象，不删库。
 */
final class RoomRegistry {

    /** 同时驻留的房间上限（与 AmbientContext 的容量一致）。 */
    private static final int MAX_ROOMS = 64;

    private static final LinkedHashMap<String, RoomSession> ROOMS = new LinkedHashMap<>();
    private static final Object LOCK = new Object();

    private RoomRegistry() {
    }

    /** 取本会话的房间；不存在就建。scope 一定经过归属断言。 */
    static RoomSession getOrCreate(String account, String talker) {
        String scope = ScopeKey.check(ScopeKey.of(account, talker), talker);
        synchronized (LOCK) {
            RoomSession room = ROOMS.get(scope);
            if (room == null) {
                room = new RoomSession(scope, talker, account);
                ROOMS.put(scope, room);
                evictIfNeeded();
            }
            room.touch();
            return room;
        }
    }

    static RoomSession get(String scope) {
        synchronized (LOCK) {
            return ROOMS.get(scope);
        }
    }

    /** 清空并移除一个房间（含数据库与群背景）。 */
    static void remove(Context context, String scope) {
        RoomSession room;
        synchronized (LOCK) {
            room = ROOMS.remove(scope);
        }
        if (room != null) {
            room.clear(context);
        }
    }

    /** 关机或重置时清掉所有内存房间对象（不删库）。 */
    static void clearAll() {
        synchronized (LOCK) {
            ROOMS.clear();
        }
    }

    static int size() {
        synchronized (LOCK) {
            return ROOMS.size();
        }
    }

    /** 超过上限时淘汰最久未活跃的房间（只清内存对象）。 */
    private static void evictIfNeeded() {
        while (ROOMS.size() > MAX_ROOMS) {
            String oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, RoomSession> e : ROOMS.entrySet()) {
                long at = e.getValue().lastActiveMs();
                if (at < oldestAt) {
                    oldestAt = at;
                    oldest = e.getKey();
                }
            }
            if (oldest == null) {
                break;
            }
            ROOMS.remove(oldest);
        }
    }
}