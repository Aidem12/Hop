; Windows blocks what comes from the network unless there is a rule. Only the devices of the same network, and only Hop's port.
!macro NSIS_HOOK_POSTINSTALL
  nsExec::Exec 'netsh advfirewall firewall delete rule name="Hop"'
  nsExec::Exec 'netsh advfirewall firewall add rule name="Hop" dir=in action=allow program="$INSTDIR\hop-app.exe" protocol=TCP localport=47321 remoteip=localsubnet'
  nsExec::Exec 'netsh advfirewall firewall add rule name="Hop" dir=in action=allow program="$INSTDIR\hop-app.exe" protocol=UDP localport=47321 remoteip=localsubnet'
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  nsExec::Exec 'netsh advfirewall firewall delete rule name="Hop"'
!macroend
