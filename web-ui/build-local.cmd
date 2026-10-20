@echo off
call H:\dev\node\npx.cmd react-router build || exit /b 1
call H:\dev\node\npx.cmd tsx copy.ts
