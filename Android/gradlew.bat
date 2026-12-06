@echo off
setlocal
set "APP_HOME=%~dp0"
if not exist "%APP_HOME%gradle\wrapper\gradle-wrapper.jar" (
 echo Run setup-gradle-wrapper.ps1 first to download the checksum-verified official Gradle 8.9 wrapper.
 exit /b 1
)
if defined JAVA_HOME (
 set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
) else (
 set "JAVA_EXE=java.exe"
)
"%JAVA_EXE%" -Dorg.gradle.appname=gradlew -classpath "%APP_HOME%gradle\wrapper\gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain %*
exit /b %ERRORLEVEL%
