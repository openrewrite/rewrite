<?xml version="1.0" encoding="utf-8"?>
<xsl:stylesheet version="1.0"
                xmlns:xsl="http://www.w3.org/1999/XSL/Transform"
                xmlns:asm="urn:schemas-microsoft-com:asm.v1"
                exclude-result-prefixes="asm">
  <xsl:output method="xml" indent="yes"/>

  <xsl:template match="@*|node()">
    <xsl:copy><xsl:apply-templates select="@*|node()"/></xsl:copy>
  </xsl:template>

  <xsl:template match="asm:dependentAssembly[asm:assemblyIdentity/@name = 'System.Text.Json'
      or asm:assemblyIdentity/@name = 'System.Text.Encodings.Web'
      or asm:assemblyIdentity/@name = 'System.IO.Pipelines'
      or asm:assemblyIdentity/@name = 'Microsoft.Bcl.AsyncInterfaces']"/>

  <xsl:template match="configuration/runtime">
    <xsl:copy>
      <xsl:apply-templates select="@*|node()"/>
      <assemblyBinding xmlns="urn:schemas-microsoft-com:asm.v1">
        <xsl:call-template name="redirect"><xsl:with-param name="name" select="'System.Text.Json'"/></xsl:call-template>
        <xsl:call-template name="redirect"><xsl:with-param name="name" select="'System.Text.Encodings.Web'"/></xsl:call-template>
        <xsl:call-template name="redirect"><xsl:with-param name="name" select="'System.IO.Pipelines'"/></xsl:call-template>
        <xsl:call-template name="redirect"><xsl:with-param name="name" select="'Microsoft.Bcl.AsyncInterfaces'"/></xsl:call-template>
      </assemblyBinding>
    </xsl:copy>
  </xsl:template>

  <xsl:template name="redirect">
    <xsl:param name="name"/>
    <dependentAssembly xmlns="urn:schemas-microsoft-com:asm.v1">
      <assemblyIdentity name="{$name}" publicKeyToken="cc7b13ffcd2ddd51" culture="neutral"/>
      <bindingRedirect oldVersion="0.0.0.0-10.0.0.16" newVersion="10.0.0.16"/>
    </dependentAssembly>
  </xsl:template>
</xsl:stylesheet>
