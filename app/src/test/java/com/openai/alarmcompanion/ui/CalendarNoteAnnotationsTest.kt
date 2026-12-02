package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.reconcile.MutationScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class CalendarNoteAnnotationsTest {
    @Test fun exactInstanceWinsOverFollowingAndRetriesAreIdempotent() {
        val context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("calendar_note_annotations.db")
        CalendarNoteAnnotations(context).use { notes ->
            val followingRequest=UUID.randomUUID().toString()
            val following=notes.save(10,100,MutationScope.THIS_AND_FOLLOWING,0,followingRequest,"  compact  ","title")
            assertEquals(1L,following.revision)
            assertEquals(following,notes.save(10,100,MutationScope.THIS_AND_FOLLOWING,0,followingRequest,"  compact  ","title"))
            assertEquals("  compact  ",notes.effective(10,200)?.noteTitle)
            assertNull(notes.effective(11,200))
            val exact=notes.save(10,200,MutationScope.THIS_OCCURRENCE,0,UUID.randomUUID().toString(),null,"body")
            assertEquals(exact,notes.effective(10,200))
            assertEquals("  compact  ",notes.effective(10,201)?.noteTitle)
            assertThrows(IllegalStateException::class.java) {
                notes.save(10,200,MutationScope.THIS_OCCURRENCE,0,UUID.randomUUID().toString(),"stale","title")
            }
            assertThrows(IllegalStateException::class.java) {
                notes.save(10,100,MutationScope.THIS_AND_FOLLOWING,0,followingRequest,"changed","title")
            }
        }
        context.deleteDatabase("calendar_note_annotations.db")
    }
}
