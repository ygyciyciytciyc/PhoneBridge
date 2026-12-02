# Android's Gradle toolchain on this workstation.
if test -x /usr/lib/jvm/java-17-openjdk/bin/javac
    set -gx JAVA_HOME /usr/lib/jvm/java-17-openjdk
    fish_add_path --global --move --prepend $JAVA_HOME/bin
end
if test -d $HOME/Android/Sdk
    set -gx ANDROID_HOME $HOME/Android/Sdk
end
