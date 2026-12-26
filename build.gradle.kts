plugins { java }

version = "1.0.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies { compileOnly("io.papermc.paper:paper-api:26.3.build.+") }

java { toolchain.languageVersion.set(JavaLanguageVersion.of(25)) }

// Stop the build if a file was uploaded to the wrong folder
tasks.jar {
    doFirst {
        listOf(
            "src/main/java/me/domain/DomainPlugin.java",
            "src/main/resources/plugin.yml",
            "src/main/resources/config.yml"
        ).forEach { require(file(it).exists()) { "Missing file: $it" } }
    }
}
