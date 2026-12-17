' Process Timer — тихий запуск при входе в Windows
Set fso = CreateObject("Scripting.FileSystemObject")
dir = fso.GetParentFolderName(WScript.ScriptFullName)
Set sh = CreateObject("WScript.Shell")
sh.Environment("Process").Item("PROCESSTIMER_STARTUP") = "1"
sh.Run """" & dir & "\ProcessTimer.exe""", 0, False