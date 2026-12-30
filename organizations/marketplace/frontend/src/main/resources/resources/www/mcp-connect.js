// Copy support for the MCP connect section. The links and address work without it.
(function () {
    const endpoint = document.getElementById('mcp-endpoint');
    const status = document.getElementById('mcp-copy-status');

    async function copyEndpoint() {
        try {
            await navigator.clipboard.writeText(endpoint.textContent.trim());
            status.textContent = 'Server address copied.';
        } catch {
            // No clipboard on plain HTTP, or permission refused: leave it selected.
            window.getSelection().selectAllChildren(endpoint);
            status.textContent = 'Copy the selected server address.';
        }
    }

    // Links keep their default action, so copying also works while a new tab opens.
    document.querySelectorAll('[data-copy-endpoint]')
        .forEach((element) => element.addEventListener('click', copyEndpoint));
})();
