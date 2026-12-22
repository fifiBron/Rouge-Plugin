plugins { java }

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("io.netty:netty-transport:4.1.118.Final")
}

java { toolchain.languageVersion.set(JavaLanguageVersion.of(21)) }

tasks.jar { archiveFileName.set("Rouge SMP plugin.jar") }
