package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class AgentExperienceUiTest {
    @Test fun optInEditRevokeAndDelete() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=HostAgentStore(context,agentId(),"app","1")
        val game=agentId()
        assertTrue(db.experiences("C").isEmpty())
        val id=db.saveExperience(game,"C","记得这次推理")
        try {
            assertTrue(db.experiences("A").isEmpty())
            assertTrue(HostAgentStore(context,agentId(),"app","1").experiences("C").isEmpty())
            db.modifyExperience(id,"新的引用",true)
            assertEquals("新的引用",db.approvedForHome("C").single())
            db.modifyExperience(id,"新的引用",false)
            assertTrue(db.approvedForHome("C").isEmpty())
            val extra=(1..4).map { db.saveExperience(game,"C","引用"+it) }
            try {
                assertEquals(listOf("引用4","引用3","引用2"),db.approvedForHome("C"))
            } finally { extra.forEach { db.deleteExperience(it) } }
        } finally { db.deleteExperience(id) }
        assertTrue(db.experiences("C").isEmpty())
    }
}
