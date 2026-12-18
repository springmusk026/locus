### Security
- **The last forms that kept a typed key or password in saved state now keep it in memory only.** These forms work like the rest since #554: what you type survives turning the phone, but the system never holds it after Locus is stopped, and the form asks again.
  - Library's MCP templates (key and variables)
  - a custom local MCP server's variables
  - service templates (token)
  - a PDF's password
  - a task's ntfy access token
  (#595)
