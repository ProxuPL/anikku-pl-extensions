import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Filman"
    versionCode = 13
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "pl"
        baseUrl = "https://filman.cc"
    }
}
