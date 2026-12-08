@echo off
setlocal
title 智哨 · 城市轨道交通末班车安全智能预警系统
set "BASE=%~dp0"
echo ==============================================
echo   智哨 一键启动：MySQL 8 - MongoDB - 后端
echo ==============================================
echo.

set "JAVA=Z:/devtools/jdk17/jdk-17.0.20.1+1/bin/java.exe"
if not exist "%JAVA%" if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java.exe"
set "MYBIN=Z:/devtools/mysql/mysql-8.0.24-winx64/bin"
set "MYSQLD=%MYBIN%/mysqld.exe"
set "MYSQLCLI=%MYBIN%/mysql.exe"
set "MYINI=Z:/devtools/mysql/my.ini"
set "MONGO=Z:/devtools/mongodb/mongodb-win32-x86_64-windows-8.0.8/bin/mongod.exe"
set "MONGO_DB=Z:/devtools/mongodb/data/db"
set "MONGO_LOG=Z:/devtools/mongodb/log/mongod.log"
set "JAR=%BASE%zhishao.jar"
set "LOGDIR=%BASE%logs"
if not exist "%LOGDIR%" mkdir "%LOGDIR%"

if not exist "%JAVA%"   ( echo [错误] 未找到 JDK 17：Z:/devtools/jdk17 & goto :fail )
if not exist "%JAR%"    ( echo [错误] 未找到 zhishao.jar：%JAR% & goto :fail )
if not exist "%MYSQLD%" ( echo [错误] 未找到 mysqld.exe & goto :fail )
if not exist "%MONGO%"  ( echo [错误] 未找到 mongod.exe & goto :fail )

rem ---------- 1. MongoDB ----------
call :listening 27017
if errorlevel 1 (
    echo [1/3] 启动 MongoDB ...
    if not exist "%MONGO_DB%" mkdir "%MONGO_DB%"
    start "zhishao-mongo" /MIN "%MONGO%" --dbpath "%MONGO_DB%" --logpath "%MONGO_LOG%" --logappend --port 27017 --bind_ip 127.0.0.1
    call :waitfor 27017 40
    if errorlevel 1 ( echo [错误] MongoDB 40 秒内未监听 27017 & goto :fail )
) else (
    echo [1/3] MongoDB 已在运行，跳过
)

rem ---------- 2. MySQL：先找哪个端口真的有 metrosafepath 库 ----------
rem  本机 3306 可能被别的 MySQL 占着（里面没有我们的库），所以不能只看端口是否在监听
set "DBPORT="
call :dbprobe 3306
if not errorlevel 1 set "DBPORT=3306"
if defined DBPORT goto :db_ready
call :dbprobe 3307
if not errorlevel 1 set "DBPORT=3307"
if defined DBPORT goto :db_ready

set "NEWPORT=3306"
call :listening 3306
if not errorlevel 1 set "NEWPORT=3307"
echo [2/3] 启动 MySQL 8（端口 %NEWPORT%）...
start "zhishao-mysql" /MIN "%MYSQLD%" --defaults-file="%MYINI%" --port=%NEWPORT%
call :waitfor %NEWPORT% 90
if errorlevel 1 ( echo [错误] MySQL %NEWPORT% 端口 90 秒内未就绪 & goto :fail )
call :dbprobe %NEWPORT%
if errorlevel 1 ( echo [错误] 端口 %NEWPORT% 上没有 metrosafepath 库，请先导入 metrosafepath_full.sql & goto :fail )
set "DBPORT=%NEWPORT%"

:db_ready
echo [2/3] MySQL 就绪（端口 %DBPORT%，库 metrosafepath）
set "DBURL=jdbc:mysql://127.0.0.1:%DBPORT%/metrosafepath?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false"

rem ---------- 3. 大模型开关 + 后端 ----------
call :llm
call :listening 3000
if errorlevel 1 (
    echo [3/3] 启动后端（约 15 至 40 秒，期间窗口不会有新输出，属正常）...
    start "zhishao-backend" /MIN cmd /c ""%JAVA%" -Dfile.encoding=UTF-8 -jar "%JAR%" --server.port=3000 "--spring.datasource.url=%DBURL%" %LLMFLAG% > "%LOGDIR%\backend.log" 2>&1"
    call :waitfor 3000 120
    if errorlevel 1 goto :fail_backend
) else (
    echo [3/3] 后端已在运行，跳过
)

echo.
echo ==============================================
echo   启动完成： http://localhost:3000
echo   数据库端口：%DBPORT%    日志：%LOGDIR%\backend.log
echo   后台窗口请勿关闭，关掉即停止对应服务
echo ==============================================
start "" http://localhost:3000
echo.
echo 本窗口 5 秒后自动关闭（服务继续在后台运行）
ping -n 6 127.0.0.1 >nul
exit /b 0

:fail_backend
echo.
echo [错误] 后端 120 秒内没有启动成功。
echo        完整日志：%LOGDIR%\backend.log
echo        关键错误行：
echo --------------------------------------------------
findstr /i /c:"ERROR" /c:"Caused by" "%LOGDIR%\backend.log"
echo --------------------------------------------------
goto :fail

:fail
echo.
echo 启动失败，请把上面的信息反馈。
pause
exit /b 1

rem ---------- 子程序：大模型开关 ----------
:llm
set "LLMFLAG="
set "ENVKEY=%METRO_LLM_API_KEY%"
if exist "%BASE%llm.env.cmd" call "%BASE%llm.env.cmd" >nul 2>nul
if defined ENVKEY set "METRO_LLM_API_KEY=%ENVKEY%"
set "ENVKEY="
if not defined METRO_LLM_ENDPOINT goto :llm_off
if not defined METRO_LLM_MODEL set "METRO_LLM_MODEL=glm-5.3"
if defined METRO_LLM_API_KEY goto :llm_on
echo.
echo   [大模型解析] 未检测到 API Key。
echo   直接按回车 = 使用本地规则解析（推荐，问答与查询功能完全一致）
echo   或粘贴 Key 后回车 = 本次启用大模型解析（只存在内存，不写入任何文件）
echo.
set "METRO_LLM_API_KEY="
set /p "METRO_LLM_API_KEY=   Key: "
for /f "tokens=* delims= " %%a in ("%METRO_LLM_API_KEY%") do set "METRO_LLM_API_KEY=%%a"
if not defined METRO_LLM_API_KEY goto :llm_off
:llm_on
echo [LLM] 本次启用 %METRO_LLM_MODEL% @ %METRO_LLM_ENDPOINT%
set "LLMFLAG=--metro.ai.llm.enabled=true"
exit /b 0
:llm_off
echo [LLM] 本次使用本地规则解析（不影响任何功能）
exit /b 0

rem ---------- 子程序：端口是否在监听 ----------
:listening
netstat -ano | findstr /C:":%~1 " | findstr LISTENING >nul
if errorlevel 1 ( exit /b 1 ) else ( exit /b 0 )

rem ---------- 子程序：探测该端口上是否有 metrosafepath 库 ----------
:dbprobe
if not exist "%MYSQLCLI%" exit /b 1
"%MYSQLCLI%" -h127.0.0.1 -P%~1 -uroot --password= --connect-timeout=3 -N -e "SELECT 1" metrosafepath >nul 2>nul
if errorlevel 1 exit /b 1
exit /b 0

:waitfor
set /a "_i=0"
:waitfor_loop
call :listening %~1
if not errorlevel 1 exit /b 0
set /a "_i+=1"
if %_i% GEQ %~2 exit /b 1
ping -n 2 127.0.0.1 >nul
goto :waitfor_loop
