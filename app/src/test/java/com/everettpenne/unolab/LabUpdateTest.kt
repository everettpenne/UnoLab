package com.everettpenne.unolab

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabUpdateTest {
    @Test fun aLauncherThatCanUpdateLabIsHandedTo() {
        assertNull(LabUpdate.obstacle(LabUpdate.MIN_LAUNCHER_CODE))
        assertNull(LabUpdate.obstacle(LabUpdate.MIN_LAUNCHER_CODE + 40))
    }

    @Test fun anOlderLauncherIsNamedAsTheThingToUpdateFirst() {
        val said = LabUpdate.obstacle(252)
        assertNotNull(said)
        assertTrue(said!!.contains(LabUpdate.MIN_LAUNCHER_NAME))
    }

    @Test fun noLauncherIsSaidPlainly() {
        assertTrue(LabUpdate.obstacle(null)!!.contains("not installed"))
    }
}
