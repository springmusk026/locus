package dev.locus.core.screenshot

/**
 * JUnit category of every [ScreenshotTest] (inherited by subclasses). A record run
 * (`recordRoborazziDebug`, CI's screenshots job) runs only this category: the module's other unit tests
 * already ran in `unitTests`, and running them again with recording on only cost minutes. The convention
 * plugin `locus.android.screenshots` names this class, so keep its name in step.
 */
interface ScreenshotCategory
