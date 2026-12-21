@echo off
chcp 65001 >nul
echo ========================================================
echo   PREPARADOR AUTOMATICO - PROJETO ANDROID CAMERA NDI
echo ========================================================
echo.
set "TARGET_SO=%~dp0app\src\main\jniLibs\arm64-v8a\libndi.so"

if exist "%TARGET_SO%" (
    echo [OK] O arquivo libndi.so ja esta na pasta correta!
) else (
    echo Procurando libndi.so (arm64-v8a) na sua pasta Downloads...
    for /r "%USERPROFILE%\Downloads" %%F in (libndi.so) do (
        echo %%F | findstr /i "arm64" >nul
        if not errorlevel 1 (
            echo Encontrado: %%F
            copy /y "%%F" "%TARGET_SO%" >nul
            echo [OK] libndi.so copiado automaticamente para o projeto!
            goto :found_so
        )
    )
    echo [AVISO] Nao encontrei o libndi.so na pasta Downloads.
    echo Por favor, baixe o NDI SDK for Android em: https://ndi.video/for-developers/ndi-sdk/download/
    echo Extraia na sua pasta Downloads e rode este arquivo novamente (ou copie libndi.so para app\src\main\jniLibs\arm64-v8a\).
)
:found_so
echo.
echo O cabeçalho Processing.NDI.Lib.h ja esta pre-configurado em app\src\main\cpp\include\!
echo Basta abrir o Android Studio, clicar em "Open" e selecionar esta pasta NdiCamera.
echo.
pause
