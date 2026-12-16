@echo off
setlocal
cd /d "%~dp0"
chcp 65001 >nul
set "DB_PASSWORD="
set "PGPORT=5432"
java -cp pg.jar Start.java
pause
