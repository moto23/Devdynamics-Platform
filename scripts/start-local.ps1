[CmdletBinding()]
param([switch]$PromptForGitHubToken)

& (Join-Path $PSScriptRoot 'dev-local.ps1') -PromptForGitHubToken:$PromptForGitHubToken
