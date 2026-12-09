#!/usr/bin/env node
'use strict';

/**
 * Appium 1.22.3 保活启动器（替代直接 node main.js）。
 *
 * 背景（2026-12-01 实测）：Appium 1.22.3 内部没有注册 uncaughtException 处理器。
 * 会话清理阶段执行 `adb shell settings delete ...` 一旦超时就会抛出未捕获异常，
 * node 的默认行为是**直接退出整个进程**，于是后端所有采集任务瞬间全部
 * "Connection refused: getsockopt"，一崩就是全链路停摆。
 *
 * 这个启动器做两件事：
 *   1. 先接管 uncaughtException / unhandledRejection，只记日志、不退出进程；
 *   2. 再调用 Appium 自己的 main()。
 *
 * 注意边界：这里只保证「不被意外异常打死」。真正的假死（端口还在、/status
 * 不应答）由 scripts/watchdog.ps1 的探活兜底，那才是杀进程重启的地方——
 * 所以不要在 watchdog 里直接起 main.js，务必经过本文件。
 *
 * 用法：
 *   node scripts/appium-keepalive.js --address 127.0.0.1 --port 4725
 *   APPIUM_HOME 指定 Appium 安装目录，默认 D:\D3SereinLab\tools\appium
 */

const fs = require('fs');
const path = require('path');

const appiumHome = process.env.APPIUM_HOME || 'D:\\D3SereinLab\\tools\\appium';
const entry = path.join(appiumHome, 'node_modules', 'appium', 'build', 'lib', 'main.js');

function log(level, message) {
    const line = `${new Date().toISOString()} [keepalive][${level}] ${message}`;
    try {
        process.stderr.write(line + '\n');
    } catch (ignored) {
        // 日志写不出去也不能影响 Appium 本身
    }
}

process.on('uncaughtException', (err) => {
    log('error', 'uncaughtException 已拦截（进程继续运行）: ' + (err && err.stack ? err.stack : err));
});
process.on('unhandledRejection', (reason) => {
    log('error', 'unhandledRejection 已拦截（进程继续运行）: ' + (reason && reason.stack ? reason.stack : reason));
});

if (!fs.existsSync(entry)) {
    log('error', `找不到 Appium 入口: ${entry}（请用 APPIUM_HOME 指定安装目录）`);
    process.exit(1);
}

try {
    const appium = require(entry);
    const run = typeof appium.main === 'function' ? appium.main : appium;
    Promise.resolve(run()).catch((err) => {
        // 起服务本身失败属于硬错误，交给 watchdog 的重启逻辑处理
        log('error', 'Appium 主流程异常: ' + (err && err.stack ? err.stack : err));
        process.exit(1);
    });
} catch (err) {
    log('error', '加载 Appium 失败: ' + (err && err.stack ? err.stack : err));
    process.exit(1);
}
