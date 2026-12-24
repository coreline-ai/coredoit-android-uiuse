//go:build !android

package main

// Other systems report their own network changes; this program only ships on Android.
func useLinks(*links) {}
