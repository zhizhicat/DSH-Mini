package app.dsh.mini.engine

/**
 * 日志脱敏：引擎日志、WebView 导航/加载记录在落盘或进入报错链路之前先过这里。
 *
 * 背景：引擎就绪时在 stdout 打一行 `dsh web: http://127.0.0.1:3080/?token=…`，
 * 访问令牌是明文。日志会被「报错链路」「引擎日志」复制到剪贴板发给他人排查，
 * 令牌不应随之流出（v111）。WebView 的内存态 URL 保持原样，只在写日志时打码。
 */
object Redactor {

    private val SECRET_QUERY = Regex("(?i)([?&](?:[a-z0-9_-]*[_.-])?(?:token|access_token|auth(?:orization)?|key|secret|password|passwd|pwd)=)[^&\\s]+")

    /** 把一行文本里的敏感查询参数值替换成 ***，其余原样保留 */
    fun line(s: String): String {
        return if (SECRET_QUERY.containsMatchIn(s)) SECRET_QUERY.replace(s, "$1***") else s
    }

    /** URL 只留协议、主机、端口、路径，去掉查询串和片段（用于导航记录） */
    fun url(u: android.net.Uri): String {
        val sb = StringBuilder()
        sb.append(u.scheme).append("://").append(u.host)
        if (u.port != -1) sb.append(':').append(u.port)
        sb.append(u.path ?: "")
        return sb.toString()
    }
}
