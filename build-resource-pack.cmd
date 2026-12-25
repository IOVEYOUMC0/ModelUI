@echo off
chcp 65001 >nul
cd /d "%~dp0"
title Model UI Lab - Build
python -X utf8 "%~dp0pack\make_pack.py" %*
pause
