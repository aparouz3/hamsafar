#!/bin/sh
# Gradle start up script for UN*X
DEFAULT_JVM_OPTS="-Xmx64m -XX:MaxMetaspaceSize=256m"
APP_NAME="Gradle"
APP_BASE_NAME=$(basename "$0")
DIR=$(cd "$(dirname "$0")" && pwd)
CLASSPATH=$DIR/gradle/wrapper/gradle-wrapper.jar

MAIN_CLASS=org.gradle.wrapper.GradleWrapperMain

if [ -n "$JAVA_HOME" ] ; then
    JAVACMD="$JAVA_HOME/bin/java"
else
    JAVACMD="java"
fi

exec "$JAVACMD" $DEFAULT_JVM_OPTS -classpath "$CLASSPATH" $MAIN_CLASS "$@"