@echo off
title CLIENT CONNECTIONS
REM Compila (se serve) ed avvia il client.
echo Compilazione...
javac -cp ".;gson.jar" *.java
if errorlevel 1 ( echo COMPILAZIONE FALLITA & pause & exit /b 1 )
echo Avvio del client...
java -cp ".;gson.jar" ClientMain client.config
pause
