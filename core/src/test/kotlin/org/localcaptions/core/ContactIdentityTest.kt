package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class ContactIdentityTest {
    @Test fun encryptedRowsCanBeGroupedOnceByIdentityNotCiphertext() {
        fun c(id:String,n:String,own:Boolean=false) = Contact(id=id,name=n,isSelf=own,createdAt=1)
        val contacts=listOf(c("1","  Я "),c("2","я"),c("3","Мама",true),c("4"," МАМА "),c("5","Пётр"),c("6","петр"))
        assertEquals(mapOf("1" to "3","2" to "3","3" to "3","4" to "3","5" to "5","6" to "5"),duplicateOwners(contacts.reversed()))
        assertEquals("3", existingContact(listOf(contacts[2]), Contact.self())!!.id)
        assertEquals("5",existingContact(listOf(contacts[4]),contacts[5])!!.id)
        assertFalse(Contact.self().type==ContactType.EXCLUDED)
    }
    @Test fun paletteFillsUnusedHuesFirstAndIdKeepsColour() {
        val contacts=mutableListOf<Contact>()
        repeat(12) { contacts += Contact(name="a$it",color=nextContactHue(contacts)) }
        assertEquals(12,contacts.distinctBy { it.color }.size); assertEquals(Contact(id="stable",name="x").color,Contact(id="stable",name="y").color)
    }
}
