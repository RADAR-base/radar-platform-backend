package org.radarbase.delegate.service

import org.radarbase.delegate.model.Group
import org.radarbase.delegate.model.Project
import org.radarbase.delegate.model.ProjectParticipant

interface ProjectService {
    suspend fun getProjects(): List<Project>

    suspend fun getProject(projectId: String): Project?

    suspend fun getProjectParticipants(projectId: String): List<ProjectParticipant>

    suspend fun getProjectParticipant(
        projectId: String,
        participantId: String,
    ): ProjectParticipant?

    suspend fun listGroups(projectName: String): List<Group>

    suspend fun createGroup(
        projectName: String,
        body: String,
    ): Pair<Int, String>

    suspend fun deleteGroup(
        projectName: String,
        groupName: String,
        unlinkSubjects: Boolean,
    ): Pair<Int, String>
}
