package com.openai.alarmcompanion.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ItemSelectionTest {
    @Test fun deletedOrFilteredEntityClearsSelection(){assertEquals(null,ItemSelection("alarm:1").reconcile(setOf("alarm:2")).stableId)}
    @Test fun visibleEntityRetainsSelection(){assertEquals("alarm:1",ItemSelection("alarm:1").reconcile(setOf("alarm:1")).stableId)}
    @Test fun explicitClearClosesNestedModalOwner(){assertEquals(null,ItemSelection("alarm:1").clear().stableId)}
}
