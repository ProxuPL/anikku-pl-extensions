import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Ekino"
    versionCode = 11
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "pl"
        baseUrl = "https://ekino.ws"
    }
}
