// Glide moves files and text between a Windows PC and an Android phone.
//
// Copyright (C) 2026 Vorpilo
// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	_ "embed"
	"errors"
	"log/slog"
	"os"
	"path/filepath"

	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/events"
	"golang.org/x/sys/windows"

	"github.com/Vorpilo/glide/internal/config"
	"github.com/Vorpilo/glide/web"
)

var (
	//go:embed LICENSE
	license string
	//go:embed THIRD-PARTY-LICENSES.md
	thirdParty string
)

func main() {
	if err := run(); err != nil {
		slog.Error("Glide stopped", "error", err)
		tell("Glide could not start.\n\n" + err.Error())
		os.Exit(1)
	}
}

// tell shows a plain Windows message, for when there is no window to use.
func tell(message string) {
	text, err := windows.UTF16PtrFromString(message)
	if err != nil {
		return
	}
	title, err := windows.UTF16PtrFromString("Glide")
	if err != nil {
		return
	}
	if _, err := windows.MessageBox(0, text, title, windows.MB_ICONERROR); err != nil {
		slog.Error("could not show a message", "error", err)
	}
}

func run() error {
	folder, err := config.Folder()
	if err != nil {
		return err
	}
	texts := map[string]string{"/license.txt": license, "/third-party.txt": thirdParty}
	phonePage, phoneErr := web.Page("phone", texts)
	window, windowErr := web.Page("desktop", texts)
	if err := errors.Join(phoneErr, windowErr); err != nil {
		return err
	}
	glide, err := newGlide(folder, phonePage)
	if err != nil {
		return err
	}

	app := application.New(application.Options{
		Name:        "Glide",
		Description: "Files and text between a PC and an Android phone",
		Services:    []application.Service{application.NewService(glide)},
		Assets:      application.AssetOptions{Handler: withRuntime(window)},
		SingleInstance: &application.SingleInstanceOptions{
			UniqueID:               "io.github.vorpilo.glide",
			OnSecondInstanceLaunch: func(application.SecondInstanceData) { glide.show() },
		},
		Windows: application.WindowsOptions{WebviewUserDataPath: filepath.Join(folder, "WebView2")},
	})
	glide.app = app
	glide.window = app.Window.NewWithOptions(application.WebviewWindowOptions{
		Title:                      "Glide",
		Width:                      1080,
		Height:                     740,
		MinWidth:                   400,
		MinHeight:                  340,
		EnableFileDrop:             true,
		DefaultContextMenuDisabled: true,
		BackgroundColour:           application.NewRGB(52, 35, 166),
		Windows: application.WindowsWindow{
			CustomTheme: application.ThemeSettings{
				LightModeActive:   titleBar(52, 35, 166),
				LightModeInactive: titleBar(52, 35, 166),
				DarkModeActive:    titleBar(52, 35, 166),
				DarkModeInactive:  titleBar(52, 35, 166),
			},
		},
	})
	glide.window.OnWindowEvent(events.Common.WindowFilesDropped, glide.dropped)
	glide.window.RegisterHook(events.Common.WindowClosing, glide.closing)
	return app.Run()
}

func titleBar(r, g, b uint8) *application.WindowTheme {
	return &application.WindowTheme{
		TitleBarColour:  application.NewRGBPtr(r, g, b),
		BorderColour:    application.NewRGBPtr(r, g, b),
		TitleTextColour: application.NewRGBPtr(255, 255, 255),
	}
}
