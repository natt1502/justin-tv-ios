@echo off
chcp 65001 >nul
set PYTHONUTF8=1
echo ============================================================
echo   JUSTIN TV - MAY CHU THUYET MINH AI VIENEU-TTS (48 kHz)
echo ============================================================
for /f "tokens=2 delims=:" %%a in ('ipconfig ^| findstr /R "192\.168\."') do echo   IP LAN may tinh:%%a
echo   Cong HTTP: 8765  ^|  UDP Auto-Discovery: 8766
echo   Giu cua so nay mo khi dang xem phim tren TV...
echo ============================================================
"C:\Users\Phuc\AppData\Local\Programs\Python\Python313\python.exe" "%~dp0vieneu_dub_server.py" --port 8765 --udp-port 8766
pause
