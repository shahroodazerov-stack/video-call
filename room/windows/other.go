//go:build !windows

package main

import "fmt"

func battery() int         { return -1 }
func onAC() bool           { return false }
func openDashboard()       {}
func showError(msg string) { fmt.Println(msg) }
func (s *server) power() {
	defer close(s.powerDone)
	s.setPower("unsupported", false)
	<-s.restore
	s.setPower("restored", false)
}
