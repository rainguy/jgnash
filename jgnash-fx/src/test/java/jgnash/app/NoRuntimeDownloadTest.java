/*
 * jGnash, a personal finance application
 * Copyright (C) 2001-2026 The jGnash contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package jgnash.app;

import java.util.ResourceBundle;

import picocli.CommandLine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NoRuntimeDownloadTest {

    @Test
    void removesRuntimeBootloaderClassesAndResources() {
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("jgnash.bootloader.BootLoader"));
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("jgnash.bootloader.BootLoaderDialog"));
        assertNull(NoRuntimeDownloadTest.class.getResource("/jgnash/bootloader/bootloader.properties"));
    }

    @Test
    void removesOpenJfxDownloadMessage() {
        final ResourceBundle bundle = ResourceBundle.getBundle("jgnash/resource/resource");
        assertFalse(bundle.containsKey("Message.OpenJfxDownload"));
    }

    @Test
    void rejectsBypassBootloaderOptionAndDoesNotAdvertiseIt() {
        final CommandLine commandLine = new CommandLine(new jGnashFx.CommandLineOptions());
        commandLine.setToggleBooleanFlags(false);
        commandLine.setUsageHelpWidth(80);

        assertThrows(CommandLine.UnmatchedArgumentException.class,
                () -> commandLine.parseArgs("--bypassBootloader"));
        assertFalse(commandLine.getUsageMessage().contains("bypassBootloader"));
    }
}
