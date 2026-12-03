# -*- coding: utf-8 -*-
"""这是事件总线示例插件，不需要可删除；默认只做日志，不产生副作用。

它演示协议 v2 的事件订阅：PLUGIN 里用 "events" 声明关心哪些事件，
服务端在事件发生时调用 on_event(evt, data)；每个处理器只有 200ms 预算，
所以这里只往 stderr 打一行日志就返回，不 sleep、不落盘、不发网络请求，
并且用 try/except 把任何异常都吞掉，绝不把异常抛回服务端。

不需要它时直接删掉本文件即可（其它插件不受影响）。
协议细节见 docs/PLUGIN-PROTOCOL-v2.md。
"""

import sys

PLUGIN = {
    "id": "sample_event",
    "label": "事件示例",
    "version": "2.0.0",
    "requires": {"jjtools": ">=2.0.0"},
    "permissions": ["network"],
    "config": [],
    "events": ["reply.before", "reply.after", "image.in", "message.recall"],
}


def on_event(evt, data):
    """事件回调：只记录一行，返回 None。任何异常都在内部消化。"""
    try:
        name = str(evt) or "?"
        detail = ""
        if isinstance(data, dict):
            keys = ",".join(sorted(str(k) for k in data.keys()))
            if keys:
                detail = " keys=" + keys
        elif data is not None:
            detail = " type=" + type(data).__name__
        print("[sample_event] %s%s" % (name, detail), file=sys.stderr)
    except Exception:
        # 事件处理器里绝不能让异常逃出去；连日志失败也一并忽略。
        pass
    return None