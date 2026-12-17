package com.retrotv.gamebox

import android.app.Application

/**
 * 进程启动最早期执行：此时 okhttp 的 keep-alive 连接池静态配置还未加载，
 * 禁用属性才会真正生效。若放在 RepoClient.init 里，连接池可能早已按
 * keep-alive=开 初始化，服务端换进程后池里残留的死连接被复用，
 * 扫描就会随机报 "unexpected end of stream"（时好时坏的根因）。
 */
class RetroTVApp : Application() {
    override fun onCreate() {
        super.onCreate()
        System.setProperty("http.keepAlive", "false")
    }
}
