#!/bin/bash
# 启动脚本
# 用法: ./start.sh [--rebuild] [--web] [--port PORT] [--profile PROFILE]
set -e

BASE_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$BASE_DIR"

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/java" ]; then
    if [ -d "$HOME/Library/Java/JavaVirtualMachines/amazon-corretto-17.jdk/Contents/Home" ]; then
        export JAVA_HOME="$HOME/Library/Java/JavaVirtualMachines/amazon-corretto-17.jdk/Contents/Home"
    fi
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}${MAVEN_HOME:+$MAVEN_HOME/bin:}$HOME/.local/bin:$PATH"

set -a
for env_file in .env .env.local; do
    if [ -f "$env_file" ]; then
        source "$env_file"
    fi
done
set +a

REBUILD=0
BUILD_WEB=0
PORT="${SERVER_PORT:-8080}"
PROFILE="${SPRING_PROFILES_ACTIVE:-}"

while [[ $# -gt 0 ]]; do
    case $1 in
        --rebuild) REBUILD=1 ;;
        --web)     BUILD_WEB=1 ;;
        --port)    PORT="$2"; shift ;;
        --profile) PROFILE="$2"; shift ;;
        *) echo "Unknown arg: $1"; exit 1 ;;
    esac
    shift
done

if [ -z "$PROFILE" ] && [ -z "${SPRING_DATASOURCE_URL:-}" ]; then
    if ! nc -z 127.0.0.1 3307 >/dev/null 2>&1 && [ -f "src/main/resources/application-local.yml" ]; then
        PROFILE="local"
        echo "ℹ️  未检测到本地 MySQL(3307)，自动启用 local profile（H2 本地库 + 关键词检索模式）"
    fi
fi

echo "=== 停止旧进程 ==="
pkill -f 'my-rag-agent-1.0.0.jar' 2>/dev/null || true
# 等待进程退出 + H2 文件锁释放
for i in $(seq 1 10); do
    pgrep -f 'my-rag-agent-1.0.0.jar' >/dev/null 2>&1 || break
    sleep 1
done
sleep 1

echo "=== 编译 ==="
# 先构建前端（产物进 src/main/resources/static），再打 jar，保证静态资源最新
if [ $BUILD_WEB -eq 1 ]; then
    (cd frontend && npm ci && npm run build)
fi
if [ $REBUILD -eq 1 ] || [ ! -f target/my-rag-agent-1.0.0.jar ]; then
    mvn -q package -DskipTests
fi

echo "=== 启动 ==="
JAVA_ARGS=(-Dfile.encoding=UTF-8 "-Dserver.port=$PORT")
if [ -n "$PROFILE" ]; then
    JAVA_ARGS+=("-Dspring.profiles.active=$PROFILE")
fi
nohup java "${JAVA_ARGS[@]}" -jar target/my-rag-agent-1.0.0.jar > app.log 2>&1 </dev/null &
disown

# 等待服务就绪（/api/health 为开放接口；KB 自动导入在启动日志中查看）
echo "=== 等待服务就绪（最多 90 秒） ==="
READY=0
for i in $(seq 1 30); do
    if curl -s -m 2 "http://localhost:$PORT/api/health" 2>/dev/null | grep -q 'UP'; then
        READY=1
        echo "✅ 服务就绪"
        break
    fi
    sleep 3
    echo -n "."
done
echo
if [ "$READY" -ne 1 ]; then
    echo "服务未就绪，请检查 app.log"
    exit 1
fi

echo "=== 服务地址 ==="
echo "http://localhost:$PORT"
echo "健康检查: http://localhost:$PORT/api/health"

echo "运行日志: app.log"
