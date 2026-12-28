package com.agclio.ui.components
import org.junit.Assert.*
import org.junit.Test
class ChatPreviewWindowTest {
 @Test fun emptyOrFarWindowNeverStartsHeavyWork() {
  assertEquals(ChatPreviewWindow(false,false), previewWindow(4, null, null, emptySet(), false))
  assertEquals(ChatPreviewWindow(false,false), previewWindow(20, 3, 6, setOf(3,4,5,6), false))
 }
 @Test fun onlyOneNeighborEachSideIsPreparedWhenIdle() {
  assertEquals(ChatPreviewWindow(true,false), previewWindow(2, 3, 6, setOf(3,4,5,6), false))
  assertEquals(ChatPreviewWindow(true,false), previewWindow(7, 3, 6, setOf(3,4,5,6), false))
  assertEquals(ChatPreviewWindow(true,true), previewWindow(4, 3, 6, setOf(3,4,5,6), false))
  assertEquals(ChatPreviewWindow(false,false), previewWindow(8, 3, 6, setOf(3,4,5,6), false))
 }
 @Test fun scrollingDoesNotMountNewHeavyNativeViews() {
  assertEquals(ChatPreviewWindow(false,false,true), previewWindow(4,3,6,setOf(3,4,5,6),true))
 }
}
