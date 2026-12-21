// A form with data-confirm deletes something, so it puts that question first, in a dialog whose button says what the
// form's own button says. Without this script the form is sent at once.
const dialog = document.getElementById("confirm-dialog");
let form;

document.addEventListener("submit", (event) => {
    const question = event.target.dataset.confirm;
    if (!question) {
        return;
    }
    event.preventDefault();
    form = event.target;
    document.getElementById("confirm-question").textContent = question;
    document.getElementById("confirm-action").textContent = form.querySelector("button[type='submit']").textContent;
    dialog.returnValue = ""; // Escape may leave the value alone, and it may still be the last question's answer
    dialog.showModal();
});

dialog.addEventListener("close", () => {
    if (dialog.returnValue === "confirm") {
        form.submit(); // sends the form without another submit event, so without asking again
    }
});
