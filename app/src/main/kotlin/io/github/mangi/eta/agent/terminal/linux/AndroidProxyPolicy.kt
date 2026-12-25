package io.github.mangi.eta.agent.terminal.linux

/**
 * Linux guest 的默认 Android 代理策略。
 *
 * 探测在 guest 启动前的 Android shell 中执行：guest 通过 env -i 启动，不能依赖宿主环境变量继承。
 * 找不到可用 HTTP 代理时保持空代理，所有网络工具自然回退直连。
 */
internal object AndroidProxyPolicy {
    private const val PROBE_URL = "https://services.gradle.org/"

    /** 在 Android 宿主 shell 中发现可用 HTTP 代理，并准备后续 env 注入所需变量。 */
    fun discoveryScript(): String = """
        eta_proxy_url=''
        eta_proxy_host=''
        eta_proxy_port=''
        eta_proxy_curl=''
        for eta_curl_candidate in /system/bin/curl /system/xbin/curl; do
          if [ -x "${'$'}eta_curl_candidate" ]; then
            eta_proxy_curl="${'$'}eta_curl_candidate"
            break
          fi
        done
        if [ -z "${'$'}eta_proxy_curl" ] && command -v curl > /dev/null 2>&1; then
          eta_proxy_curl=${'$'}(command -v curl)
        fi
        eta_proxy_hosts() {
          printf '%s\n' 127.0.0.1
          if command -v ip > /dev/null 2>&1; then
            ip -4 -o addr show 2> /dev/null | while read -r eta_proxy_line; do
              set -- ${'$'}eta_proxy_line
              eta_proxy_ip=${'$'}4
              eta_proxy_ip=${'$'}{eta_proxy_ip%%/*}
              case "${'$'}eta_proxy_ip" in
                ''|127.*) ;;
                *.*) printf '%s\n' "${'$'}eta_proxy_ip" ;;
              esac
            done
          fi
        }
        eta_proxy_ports() {
          printf '%s\n' 7890 7891 7897 1080 10808 2080 9090
          for eta_proxy_table in /proc/net/tcp /proc/net/tcp6; do
            [ -r "${'$'}eta_proxy_table" ] || continue
            while read -r eta_proxy_line; do
              case "${'$'}eta_proxy_line" in
                sl*) continue ;;
              esac
              set -- ${'$'}eta_proxy_line
              [ "${'$'}4" = 0A ] || continue
              eta_proxy_local=${'$'}2
              eta_proxy_local=${'$'}{eta_proxy_local#*:}
              printf '%d\n' "0x${'$'}eta_proxy_local" 2> /dev/null || true
            done < "${'$'}eta_proxy_table"
          done
        }
        if [ -n "${'$'}HTTP_PROXY" ]; then
          eta_proxy_url="${'$'}HTTP_PROXY"
        elif [ -n "${'$'}HTTPS_PROXY" ]; then
          eta_proxy_url="${'$'}HTTPS_PROXY"
        elif [ -n "${'$'}http_proxy" ]; then
          eta_proxy_url="${'$'}http_proxy"
        elif [ -n "${'$'}https_proxy" ]; then
          eta_proxy_url="${'$'}https_proxy"
        elif [ -d /data/adb ] || [ -f /system/build.prop ]; then
          if [ -n "${'$'}eta_proxy_curl" ]; then
            for eta_proxy_host in ${'$'}(eta_proxy_hosts); do
            for eta_proxy_port in ${'$'}(eta_proxy_ports); do
              eta_proxy_candidate="http://${'$'}eta_proxy_host:${'$'}eta_proxy_port"
              if "${'$'}eta_proxy_curl" --proxy "${'$'}eta_proxy_candidate" --noproxy '' \
                  --connect-timeout 1 --max-time 2 --silent --show-error \
                  -o /dev/null ${PROBE_URL}; then
                eta_proxy_url="${'$'}eta_proxy_candidate"
                break 2
              fi
            done
          done
          fi
        fi
        ${prepareProxyVariablesScript()}
    """.trimIndent().replace("${PROBE_URL}", PROBE_URL)

    /** 在已知 eta_proxy_url 后，计算 Java/Gradle 代理参数；空 URL 表示直连。 */
    fun prepareProxyVariablesScript(): String = """
        if [ -n "${'$'}eta_proxy_url" ]; then
          eta_proxy_host=${'$'}{eta_proxy_url#http://}
          eta_proxy_host=${'$'}{eta_proxy_host%:*}
          eta_proxy_port=${'$'}{eta_proxy_url##*:}
          eta_java_proxy_options="-Dhttp.proxyHost=${'$'}eta_proxy_host -Dhttp.proxyPort=${'$'}eta_proxy_port -Dhttps.proxyHost=${'$'}eta_proxy_host -Dhttps.proxyPort=${'$'}eta_proxy_port -Dhttp.nonProxyHosts=localhost|127.*|[::1] -Dhttps.nonProxyHosts=localhost|127.*|[::1]"
        else
          eta_proxy_host=''
          eta_proxy_port=''
          eta_java_proxy_options=''
        fi
    """.trimIndent()

    /** 放在 /usr/bin/env -i 后的动态参数；Shell 会在执行 env 前展开 eta_proxy_* 变量。 */
    fun dynamicEnvironmentAssignments(): String = """
        HTTP_PROXY="${'$'}eta_proxy_url"
        HTTPS_PROXY="${'$'}eta_proxy_url"
        ALL_PROXY="${'$'}eta_proxy_url"
        http_proxy="${'$'}eta_proxy_url"
        https_proxy="${'$'}eta_proxy_url"
        all_proxy="${'$'}eta_proxy_url"
        NO_PROXY="localhost,127.0.0.1,::1"
        no_proxy="localhost,127.0.0.1,::1"
        JAVA_TOOL_OPTIONS="${'$'}eta_java_proxy_options"
        GRADLE_OPTS="${'$'}eta_java_proxy_options"
    """.trimIndent().replace("\n", " ")
}
