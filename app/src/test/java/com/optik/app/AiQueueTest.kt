package com.optik.app

import android.content.Context
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AiQueueTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context

    @Test fun unfinishedPhotoSurvivesRestartButNotEndlessly() {
        val photo = File(app.cacheDir, "shot.jpg").apply { writeText("foto") }
        val uri = Uri.parse("content://media/external/images/media/42")
        AiQueue(app).add(photo, uri, 12.5f, upright = false, light = true)

        var job = AiQueue(app).waiting().single()
        assertEquals(uri, job.uri)
        assertEquals(12.5f, job.zoom, 0.001f)
        assertEquals("foto", job.file.readText())
        assertTrue(job.light && !job.upright)

        AiQueue(app).started(job)
        job = AiQueue(app).waiting().single()
        AiQueue(app).started(job)
        assertTrue("twice crashed, not tried again", AiQueue(app).waiting().isEmpty())
    }
}
