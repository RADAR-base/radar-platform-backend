package org.radarbase.gatewayauth

/** Keto permit names: exactly the radar-auth `Permission` names. */
object Permits {
    const val PROJECT_READ = "PROJECT_READ"
    const val PROJECT_UPDATE = "PROJECT_UPDATE"
    const val SUBJECT_READ = "SUBJECT_READ"
    const val SUBJECT_UPDATE = "SUBJECT_UPDATE"
    const val SUBJECT_CREATE = "SUBJECT_CREATE"
    const val USER_READ = "USER_READ"
    const val USER_UPDATE = "USER_UPDATE"
    const val USER_CREATE = "USER_CREATE"
    const val ROLE_UPDATE = "ROLE_UPDATE"
}

/** Keto namespaces; object ids are project name, organization name, subject login and user login. */
object Namespaces {
    /** Global roles (SYS_ADMIN): one object, [PLATFORM_OBJECT]. */
    const val PLATFORM = "Platform"
    const val PLATFORM_OBJECT = "radar"
    const val ORGANIZATION = "Organization"
    const val PROJECT = "Project"
    const val SUBJECT = "Subject"
    const val USER = "User"
}
