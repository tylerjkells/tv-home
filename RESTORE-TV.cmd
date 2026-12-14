@echo off
rem Undo everything tv-home did to the Family Room TV (Sony BRAVIA): re-enables every app in
rem examples\sony-bravia-ae2\debloat.txt, brings back the stock Google TV home screen and makes it
rem the default again. The tv-home launcher stays installed but unused (uninstall it in Settings > Apps).
rem
rem Before running, on the TV:
rem   1. Connect the TV to Wi-Fi (Wireless debugging doesn't work over Ethernet).
rem   2. Settings > System > Developer options > Wireless debugging: turn it on, then open it.
rem   3. Note the "IP address & Port" it shows.
setlocal
cd /d "%~dp0"
set "ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"

set /p HOSTPORT=TV IP address and port from the Wireless debugging screen (e.g. 192.168.1.18:41234):
for /f "tokens=1,2 delims=:" %%a in ("%HOSTPORT%") do (set "TV_HOST=%%a" & set "TV_PORT=%%b")

"%ADB%" connect %HOSTPORT% | find "connected to" >nul
if errorlevel 1 (
  echo.
  echo Couldn't connect. If this computer isn't paired with the TV anymore, choose
  echo "Pair device with pairing code" on the TV, run the line below with the pairing IP:port and code,
  echo then run this script again:
  echo   "%ADB%" pair IP:PORT CODE
  pause
  exit /b 1
)

"%ProgramFiles%\Git\bin\bash.exe" tools/restore.sh examples/sony-bravia-ae2/debloat.txt
pause
