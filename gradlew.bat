@rem Gradle start up script for Windows
@setlocal
set DEFAULT_JVM_OPTS="-Xmx64m" "-XX:MaxMetaspaceSize=256m"
set APP_NAME=Gradle
set APP_BASE_NAME=%~n0
set DIR=%~dp0
set CLASSPATH=%DIR%gradle\wrapper\gradle-wrapper.jar
set MAIN_CLASS=org.gradle.wrapper.GradleWrapperMain

if "%JAVA_HOME%"=="" (
    set JAVACMD=java
) else (
    set JAVACMD="%JAVA_HOME%\bin\java.exe"
)

%JAVACMD% %DEFAULT_JVM_OPTS% -classpath "%CLASSPATH%" %MAIN_CLASS% %*